# -*- coding: utf-8 -*-
"""AG-P2 C 段判据：注册表三级加载链、基线防漂移、/ready 状态项、探活 503 原因、worker 降级收尾。"""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import yaml

from app.ops_registry.loader import (
    DEFAULT_BASELINE_DIR,
    LoadedRegistry,
    load_registry,
    load_registry_from_dir,
)
from ops_registry_fixtures import copy_minimal_registry, copy_repo_registry, write_minimal_registry

REPO_ROOT = Path(__file__).resolve().parents[2]
REPO_REGISTRY = REPO_ROOT / "document" / "ops" / "registry"


def _break_scenarios(directory: Path) -> None:
    """删掉 scenarios.yaml：主目录必失败。"""
    (directory / "scenarios.yaml").unlink()


def test_primary_ok_source_primary(tmp_path):
    loaded = load_registry(primary_dir=copy_repo_registry(tmp_path),
                           baseline_dir=DEFAULT_BASELINE_DIR)
    assert loaded.source == "primary"
    assert loaded.degraded is False
    assert loaded.degraded_reason is None
    assert loaded.registry is not None
    assert loaded.available is True


def test_broken_primary_falls_back_to_baseline(tmp_path):
    primary = copy_repo_registry(tmp_path)
    _break_scenarios(primary)
    loaded = load_registry(primary_dir=primary, baseline_dir=DEFAULT_BASELINE_DIR)
    assert loaded.source == "baseline"
    assert loaded.degraded is True
    assert loaded.degraded_reason
    assert loaded.registry is not None
    assert len(loaded.registry.scenarios) == 24


def test_both_broken_source_none(tmp_path):
    primary = copy_minimal_registry(tmp_path, "primary")
    _break_scenarios(primary)
    baseline = tmp_path / "empty-baseline"
    baseline.mkdir()
    loaded = load_registry(primary_dir=primary, baseline_dir=baseline)
    assert loaded.registry is None
    assert loaded.source == "none"
    assert loaded.degraded is True
    assert loaded.degraded_reason
    assert loaded.available is False


def test_baseline_digest_matches_repository_registry(tmp_path):
    """基线防漂移：随包基线与 document/ops/registry 的 canonical digest 必须相等。"""
    repo_digest = load_registry_from_dir(REPO_REGISTRY).digest()
    baseline_digest = load_registry_from_dir(DEFAULT_BASELINE_DIR).digest()
    assert baseline_digest == repo_digest

    # 改主目录（临时副本）任一字段而不同步基线 ⇒ digest 不等
    altered = copy_repo_registry(tmp_path)
    hypotheses = yaml.safe_load((altered / "hypotheses.yaml").read_text(encoding="utf-8"))
    hypotheses["hypotheses"][0]["statement"] += "（改动）"
    (altered / "hypotheses.yaml").write_text(
        yaml.safe_dump(hypotheses, allow_unicode=True, sort_keys=False), encoding="utf-8")
    assert load_registry_from_dir(altered).digest() != baseline_digest


def test_degraded_load_reports_meta_fields(tmp_path):
    primary = copy_repo_registry(tmp_path)
    _break_scenarios(primary)
    loaded = load_registry(primary_dir=primary, baseline_dir=DEFAULT_BASELINE_DIR)
    meta = loaded.to_meta()
    assert meta["registry_source"] == "baseline"
    assert meta["registry_degraded"] is True
    assert meta["registry_degraded_reason"]
    assert meta["registry_digest"] == loaded.registry.digest()
    assert meta["registry_version"] == loaded.registry.registry_version


async def _get_ready(app):
    import httpx

    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as client:
        return await client.get("/ready")


def _ready_app(build_app, monkeypatch, tmp_path, *, loaded: LoadedRegistry):
    import app.main as app_main

    app = build_app()
    app.state.settings = app.state.settings.__class__(
        **{**app.state.settings.__dict__, "readiness_check_db": False})
    monkeypatch.setattr(app_main, "_checkpoint_dir", lambda s: tmp_path / "ckpt")
    monkeypatch.setattr(app_main, "_db_ping", lambda s: True)
    app.state.ops_registry = loaded
    return app


async def test_ready_200_primary_503_degraded_503_unavailable(build_app, monkeypatch, tmp_path):
    primary_loaded = load_registry(primary_dir=copy_repo_registry(tmp_path),
                                   baseline_dir=DEFAULT_BASELINE_DIR)
    resp = await _get_ready(_ready_app(build_app, monkeypatch, tmp_path, loaded=primary_loaded))
    assert resp.status_code == 200
    assert resp.json()["data"] == {"ready": True}

    degraded_loaded = load_registry(primary_dir=tmp_path / "missing", baseline_dir=DEFAULT_BASELINE_DIR)
    assert degraded_loaded.source == "baseline"
    resp = await _get_ready(_ready_app(build_app, monkeypatch, tmp_path, loaded=degraded_loaded))
    assert resp.status_code == 503
    assert "registry_degraded" in resp.json()["data"]["reasons"]

    none_loaded = load_registry(primary_dir=tmp_path / "missing",
                                baseline_dir=tmp_path / "missing-baseline")
    assert none_loaded.source == "none"
    resp = await _get_ready(_ready_app(build_app, monkeypatch, tmp_path, loaded=none_loaded))
    assert resp.status_code == 503
    assert "registry_unavailable" in resp.json()["data"]["reasons"]


class _Handler(BaseHTTPRequestHandler):
    status = 503
    body = b'{"code": 50301, "message": "not ready", "data": {"reasons": ["registry_degraded"]}}'

    def do_GET(self):  # noqa: N802
        self.send_response(self.status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(self.body)

    def log_message(self, *args):
        pass


def _serve(status: int, body: bytes):
    handler = type("_H", (_Handler,), {"status": status, "body": body})
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://127.0.0.1:{server.server_address[1]}/ready"


def test_ready_probe_reads_reason_from_503_body():
    from jobs import ops_ready_probe

    server, url = _serve(503, json.dumps({
        "code": 50301, "message": "not ready",
        "data": {"reasons": ["registry_degraded"]}}).encode())
    try:
        assert ops_ready_probe.probe(url) == (False, "registry_degraded")
    finally:
        server.shutdown()

    server, url = _serve(503, json.dumps({"code": 50301, "data": {"reasons": []}}).encode())
    try:
        assert ops_ready_probe.probe(url) == (False, "http-503")
    finally:
        server.shutdown()

    server, url = _serve(503, b"not-json")
    try:
        assert ops_ready_probe.probe(url) == (False, "http-503")
    finally:
        server.shutdown()


async def test_worker_none_mode_skips_claim_but_finalizes_expired_and_recoverable(monkeypatch):
    from app import ops_registry
    from jobs import ops_diagnose, ops_worker

    async def must_not_run(*_a, **_kw):
        raise AssertionError("无注册表降级态不得 claim 新 run")

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", must_not_run)

    recovered: list[int] = []

    class _Runtime:
        worker_id = "w"
        lease_seconds = 60

        def __init__(self):
            self.ops: list[int] = []

        def lifecycle(self, **kw):
            self.ops.append(kw["op"])
            return {"result_code": "QUEUE_TIMEOUT_FINALIZED"}

    def recover(run_id, *, runtime):
        recovered.append(run_id)
        return {"result": "RECOVERED", "final_status": 4}

    monkeypatch.setattr(ops_diagnose, "recover_expired_run", recover)
    rt = _Runtime()
    ops_registry.set_current_registry(LoadedRegistry(None, "none", True, "both broken"))
    try:
        worker = ops_worker.DiagnosisWorker(
            runtime=rt,
            candidates_fn=lambda: ops_worker.WorkerCandidates(
                claimable=[1], queue_expired=[2], recoverable=[3]),
            executor_factory=lambda: (lambda messages: "{}"),
            usage_getter=lambda: None, model_version="t",
            cancel_check_factory=lambda run_id: (lambda: False),
            max_concurrent=1, scan_interval=0.01)
        out = await worker.run_once()
    finally:
        ops_registry.reset_current_registry()

    assert out["claimed"] is None
    assert out["queue_timeout"] == ["QUEUE_TIMEOUT_FINALIZED"]
    assert out["recovered"] == ["RECOVERED"]
    assert rt.ops == [5]
    assert recovered == [3]


async def test_worker_primary_mode_still_claims(monkeypatch, tmp_path):
    """对照：正常态（primary）照常领取候选。"""
    from app import ops_registry
    from jobs import ops_diagnose, ops_worker

    started: list[int] = []

    async def fake_run(run_id, **_kw):
        started.append(run_id)
        return {"result": "DONE"}

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", fake_run)

    class _Runtime:
        worker_id = "w"
        lease_seconds = 60

    primary = load_registry(primary_dir=copy_repo_registry(tmp_path),
                            baseline_dir=DEFAULT_BASELINE_DIR)
    ops_registry.set_current_registry(primary)
    try:
        worker = ops_worker.DiagnosisWorker(
            runtime=_Runtime(),
            candidates_fn=lambda: ops_worker.WorkerCandidates(
                claimable=[11], queue_expired=[], recoverable=[]),
            executor_factory=lambda: (lambda messages: "{}"),
            usage_getter=lambda: None, model_version="t",
            cancel_check_factory=lambda run_id: (lambda: False),
            max_concurrent=1, scan_interval=0.01)
        out = await worker.run_once()
        await worker.drain()
    finally:
        ops_registry.reset_current_registry()

    assert out["claimed"] == 11
    assert started == [11]


async def test_directed_snapshot_records_registry_metadata():
    from jobs import ops_diagnose

    snap = ops_diagnose._directed_snapshot(domain="A", incident={"type": "PAY_ORDER_MISMATCH"},
                                           model_version="m")
    diagnosis = snap["diagnosis"]
    assert diagnosis["registry_source"] == "primary"
    assert len(diagnosis["registry_digest"]) == 64
    assert diagnosis["registry_version"]
    assert diagnosis["registry_degraded"] is False


# ---------------------------------------------------------------------------
# Task 6：续跑绑定 checkpoint 里的场景 digest
# ---------------------------------------------------------------------------

class _FakeCheckpoint:
    def __init__(self, scenario: dict | None):
        self.checkpoint = {"channel_values": ({"scenario": scenario} if scenario is not None else {})}

    def __getitem__(self, index):
        return (None, self.checkpoint, {}, None, None)[index]


class _FakeCheckpointer:
    def __init__(self, scenario: dict | None):
        self._tuple = _FakeCheckpoint(scenario) if scenario is not None else None
        self.deleted: list[str] = []

    async def aget_tuple(self, thread):
        return self._tuple

    async def adelete_thread(self, thread_id):
        self.deleted.append(thread_id)


class _ResumeRuntime:
    worker_id = "w"
    lease_seconds = 60

    def __init__(self):
        self.calls: list[dict] = []

    def load_run(self, run_id):
        return {"status": 2}

    def lifecycle(self, **kwargs):
        self.calls.append(kwargs)
        if kwargs["op"] == 3:
            return {"result_code": "TAKEN_OVER", "new_fence": 5, "actual_status": 2}
        return {"result_code": "FINISHED", "actual_status": kwargs.get("final_status")}


async def test_resume_checks_digest_and_refuses_on_mismatch(monkeypatch):
    from jobs import ops_diagnose

    async def must_not_run(*_a, **_kw):
        raise AssertionError("digest 不一致不得续跑")

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", must_not_run)
    rt = _ResumeRuntime()
    saver = _FakeCheckpointer({"kind": "resolved", "scenario_id": "payment_not_posted",
                               "registry_digest": "old-digest"})
    out = await ops_diagnose.resume_expired_run(9, runtime=rt, checkpointer=saver)
    assert out["final_status"] == 4
    assert out["reason"] == "REGISTRY_CHANGED_OR_UNKNOWN"
    final = [c for c in rt.calls if c["op"] == 4][-1]
    assert final["final_status"] == 4
    assert final["snapshot"]["terminal_reason"] == "REGISTRY_CHANGED_OR_UNKNOWN"
    assert saver.deleted == ["ops-run-9"]


async def test_resume_missing_digest_in_checkpoint_refuses(monkeypatch):
    from jobs import ops_diagnose

    async def must_not_run(*_a, **_kw):
        raise AssertionError("checkpoint 无绑定字段不得续跑")

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", must_not_run)
    rt = _ResumeRuntime()
    saver = _FakeCheckpointer({"kind": "resolved", "scenario_id": "payment_not_posted"})
    out = await ops_diagnose.resume_expired_run(9, runtime=rt, checkpointer=saver)
    assert out["final_status"] == 4
    assert out["reason"] == "REGISTRY_CHANGED_OR_UNKNOWN"


async def test_resume_no_checkpoint_tuple_refuses(monkeypatch):
    """checkpoint 里查不到该 thread（丢失）⇒ 视为绑定缺失，不冒险续跑。"""
    from jobs import ops_diagnose

    async def must_not_run(*_a, **_kw):
        raise AssertionError("无 checkpoint 状态不得续跑")

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", must_not_run)
    rt = _ResumeRuntime()
    saver = _FakeCheckpointer(None)
    out = await ops_diagnose.resume_expired_run(9, runtime=rt, checkpointer=saver)
    assert out["final_status"] == 4
    assert out["reason"] == "REGISTRY_CHANGED_OR_UNKNOWN"


async def test_resume_matching_digest_proceeds(monkeypatch):
    from app.ops_registry import current_registry
    from jobs import ops_diagnose

    digest = current_registry().registry.digest()
    calls = {}

    async def fake_run(run_id, **kwargs):
        calls.update({"run_id": run_id, **kwargs})
        return {"result": "DONE", "run_id": run_id}

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", fake_run)
    rt = _ResumeRuntime()
    saver = _FakeCheckpointer({"kind": "resolved", "scenario_id": "payment_not_posted",
                               "registry_digest": digest})
    out = await ops_diagnose.resume_expired_run(9, runtime=rt, checkpointer=saver)
    assert out["result"] == "DONE" and out["resumed"] is True
    assert calls["run_id"] == 9 and calls["claim_fence"] == 5


async def test_resume_cancelling_does_not_check_digest(monkeypatch):
    from jobs import ops_diagnose

    class _Runtime:
        worker_id = "w"
        lease_seconds = 60

        def load_run(self, run_id):
            return {"status": 6}

        def lifecycle(self, **kwargs):
            if kwargs["op"] == 3:
                return {"result_code": "TAKEN_OVER", "new_fence": 7, "actual_status": 6}
            return {"result_code": "FINISHED", "actual_status": 7}

    saver = _FakeCheckpointer({"kind": "resolved", "registry_digest": "old"})
    out = await ops_diagnose.resume_expired_run(9, runtime=_Runtime(), checkpointer=saver)
    assert out["final_status"] == 7
    assert saver.deleted == ["ops-run-9"]


async def test_scenario_node_writes_registry_digest():
    """coordinate_node 写进 state 的 scenario 必须带当前注册表 digest（续跑绑定依据）。"""
    from tests.test_ops_diagnosis import _Harness, _g_task, _coord_plan

    digest = load_registry_from_dir(REPO_REGISTRY).digest()
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
        "A": [lambda: '{"findings": [], "unresolved": [], "follow_up": []}'],
        "analyst": [lambda: '{"hypotheses": []}'],
        "planner": [lambda: '{"action": null, "params": {}}'],
    })
    final = await h.run()
    assert final["scenario"]["registry_digest"] == digest


# ---------------------------------------------------------------------------
# 审查修复（2026-12-30）：Critical #1 校验异常不得绕过三级兜底；Important #2 门面随注册表切换刷新；
# Important #4 actions.yaml 保持 fail-loud 不参与兜底
# ---------------------------------------------------------------------------

def test_schema_invalid_primary_falls_back_not_raises(tmp_path):
    """主目录 schema 校验错（多余键/类型错/playbook version 非整数）必须走兜底而不是抛异常。"""
    # 多余键（extra=forbid → pydantic ValidationError）
    primary = copy_repo_registry(tmp_path, "p1")
    scenarios = yaml.safe_load((primary / "scenarios.yaml").read_text(encoding="utf-8"))
    scenarios["scenarios"][0]["unexpected_extra_key"] = "x"
    (primary / "scenarios.yaml").write_text(
        yaml.safe_dump(scenarios, allow_unicode=True, sort_keys=False), encoding="utf-8")
    loaded = load_registry(primary_dir=primary, baseline_dir=DEFAULT_BASELINE_DIR)
    assert loaded.source == "baseline" and loaded.degraded is True and loaded.registry is not None

    # playbook version 非整数（裸 ValueError）
    primary2 = copy_repo_registry(tmp_path, "p2")
    book = primary2 / "playbooks" / "order_payment_consistency.md"
    book.write_text(book.read_text(encoding="utf-8").replace("version: 1", "version: abc", 1),
                    encoding="utf-8")
    loaded2 = load_registry(primary_dir=primary2, baseline_dir=DEFAULT_BASELINE_DIR)
    assert loaded2.source == "baseline" and loaded2.registry is not None

    # queries 形状错（顶层 queries 不是 list）
    primary3 = copy_repo_registry(tmp_path, "p3")
    q = yaml.safe_load((primary3 / "queries.yaml").read_text(encoding="utf-8"))
    q["queries"] = "not-a-list"
    (primary3 / "queries.yaml").write_text(
        yaml.safe_dump(q, allow_unicode=True, sort_keys=False), encoding="utf-8")
    loaded3 = load_registry(primary_dir=primary3, baseline_dir=DEFAULT_BASELINE_DIR)
    assert loaded3.source == "baseline" and loaded3.registry is not None
    # 主目录与基线都坏 → none，不抛异常
    loaded4 = load_registry(primary_dir=primary, baseline_dir=primary2)
    assert loaded4.source == "none" and loaded4.registry is None


def test_facade_constants_refresh_when_current_registry_changes(tmp_path):
    """set_current_registry 后旧常量（SCENARIOS 等）必须反映新注册表；none 态退化为空并让自检报错。"""
    from app import ops_registry, ops_scenarios
    from app.tools import ops_tools

    original = ops_registry.current_registry()
    try:
        mini = load_registry(primary_dir=write_minimal_registry(tmp_path / "mini"),
                             baseline_dir=DEFAULT_BASELINE_DIR)
        ops_registry.set_current_registry(mini)
        assert len(ops_scenarios.SCENARIOS) == 1
        assert len(ops_scenarios.HYPOTHESES) == 1
        assert ops_scenarios.SCENARIO_BY_ID.get("demo_scenario") is not None
        # 旧 24 场景之一不复存在（迷你注册表只有 demo_scenario）
        assert "payment_not_posted" not in ops_scenarios.SCENARIO_BY_ID
        assert "db_readonly:demo_evidence" in ops_tools.TOOL_WHITELIST["A"]
        assert ops_tools.TOOL_WHITELIST["B"] == frozenset()

        none_loaded = LoadedRegistry(None, "none", True, "broken")
        ops_registry.set_current_registry(none_loaded)
        assert ops_scenarios.SCENARIOS == ()
        assert ops_scenarios.HYPOTHESES == ()
        assert ops_tools.TOOL_WHITELIST["A"] == frozenset()
        assert ops_tools.QUERY_CATALOG == ()
        import pytest as _pytest
        with _pytest.raises(ops_scenarios.ScenarioRegistryError):
            ops_scenarios.validate_registry()
    finally:
        ops_registry.set_current_registry(original)


def test_actions_yaml_missing_fails_loud_not_fallback(tmp_path, monkeypatch):
    """actions.yaml 缺失必须抛 ActionsFileError（fail-loud），不得折成 registry baseline/none。"""
    import pytest as _pytest
    from app import ops_actions

    monkeypatch.setenv("MALL_OPS_ACTIONS_PATH", str(tmp_path / "missing-actions.yaml"))
    with _pytest.raises(ops_actions.ActionsFileError):
        load_registry(primary_dir=copy_repo_registry(tmp_path),
                      baseline_dir=DEFAULT_BASELINE_DIR)


async def test_scenarios_route_returns_503_in_source_none(build_app):
    """无注册表降级态：GET /ops/scenarios 返回 503 OPS_REGISTRY_UNAVAILABLE（不伪造选项）。"""
    import httpx
    from conftest import INTERNAL_TOKEN

    app = build_app()
    app.state.ops_registry = LoadedRegistry(None, "none", True, "both broken")
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as client:
        resp = await client.get("/ops/scenarios",
                                headers={"X-Mall-Internal-Token": INTERNAL_TOKEN})
    assert resp.status_code == 503
    body = resp.json()
    assert body["data"]["reason"] == "OPS_REGISTRY_UNAVAILABLE"
    assert body["data"]["registry_source"] == "none"
    assert body["data"]["registry_degraded"] is True
    assert "scenarios" not in body["data"]
    assert "OPS_REGISTRY_UNAVAILABLE" in body["message"]


def test_loaded_registry_meta_and_equivalence_lengths():
    """A 段夹具与仓库注册表条目数严格相等（防 zip 静默截断）。"""
    import json

    legacy = json.loads((Path(__file__).resolve().parent / "fixtures" /
                         "ops_registry_legacy.json").read_text(encoding="utf-8"))
    registry = load_registry_from_dir(REPO_REGISTRY)
    by_id = {s.scenario_id: s for s in registry.scenarios}
    assert len(legacy["scenarios"]) == len(registry.scenarios) == 24
    assert {row["scenario_id"] for row in legacy["scenarios"]} == set(by_id)
    assert len(legacy["hypotheses"]) == len(registry.hypotheses) == 29
    for row in legacy["scenarios"]:
        assert row["scenario_id"] in by_id


def test_env_var_takes_precedence_over_settings_dir(tmp_path, monkeypatch):
    """01 §1 口径：MALL_OPS_REGISTRY_DIR 优先于 mall.ops.registry.dir 配置。"""
    env_dir = write_minimal_registry(tmp_path / "env-reg")
    settings = type("S", (), {"ops_registry_dir": str(tmp_path / "missing-settings-dir")})()
    monkeypatch.setenv("MALL_OPS_REGISTRY_DIR", str(env_dir))
    loaded = load_registry(settings, baseline_dir=DEFAULT_BASELINE_DIR)
    assert loaded.source == "primary"
    assert loaded.registry is not None
    assert len(loaded.registry.scenarios) == 1
