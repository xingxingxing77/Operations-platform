# -*- coding: utf-8 -*-
"""L0b 常驻诊断消费端判据：容量、领取冲突、独立恢复、受控停止、进程身份。

全部用假 runtime / 假 run_diagnosis，不连数据库、不调模型。真库档在 ops_diagnosis 的
`MALL_OPS_TEST_MYSQL` 里另记。
"""

from __future__ import annotations

import asyncio

import pytest

from jobs import ops_diagnose, ops_worker


class FakeRuntime:
    worker_id = "it-worker"
    lease_seconds = 600

    def __init__(self) -> None:
        self.calls: list[dict] = []

    def lifecycle(self, **kw) -> dict:
        self.calls.append(kw)
        if kw["op"] == 5:
            return {"result_code": "QUEUE_TIMEOUT_FINALIZED"}
        return {"result_code": "FINISHED"}


def _candidates(claimable=(), expired=(), recoverable=()):
    return lambda: ops_worker.WorkerCandidates(
        claimable=list(claimable), queue_expired=list(expired), recoverable=list(recoverable))


def _worker(monkeypatch, rt, cand, *, run_fn=None, recover_fn=None,
            max_concurrent=1, stop_timeout=0.2) -> ops_worker.DiagnosisWorker:
    if run_fn is not None:
        monkeypatch.setattr(ops_diagnose, "run_diagnosis", run_fn)
    if recover_fn is not None:
        monkeypatch.setattr(ops_diagnose, "recover_expired_run", recover_fn)
    return ops_worker.DiagnosisWorker(
        runtime=rt, candidates_fn=cand,
        executor_factory=lambda: (lambda messages: "{}"),
        usage_getter=lambda: None, model_version="it",
        cancel_check_factory=lambda run_id: (lambda: False),
        max_concurrent=max_concurrent, scan_interval=0.01, stop_timeout=stop_timeout)


async def test_run_once_finalizes_expired_queue_and_recovers(monkeypatch):
    """排队到期走 op=5；可恢复走 recover_expired_run；无候选时不领取。"""
    rt = FakeRuntime()
    recovered: list[int] = []

    def recover(run_id, *, runtime):
        recovered.append(run_id)
        return {"result": "RECOVERED", "final_status": 4}

    async def no_run(*_a, **_kw):
        raise AssertionError("没有可领取候选时不得调用 run_diagnosis")

    w = _worker(monkeypatch, rt, _candidates(claimable=[], expired=[1], recoverable=[2]),
                run_fn=no_run, recover_fn=recover)
    out = await w.run_once()
    assert out["queue_timeout"] == ["QUEUE_TIMEOUT_FINALIZED"]
    assert out["recovered"] == ["RECOVERED"]
    assert recovered == [2]
    assert rt.calls[0]["op"] == 5 and rt.calls[0]["run_id"] == 1


async def test_capacity_one_claims_only_one(monkeypatch):
    """max_concurrent=1：已有长任务时第二轮不再领取。"""
    started: list[int] = []
    release = asyncio.Event()

    async def run(run_id, **_kw):
        started.append(run_id)
        await release.wait()
        return {"result": "DONE"}

    w = _worker(monkeypatch, FakeRuntime(), _candidates(claimable=[10, 11]), run_fn=run)
    first = await w.run_once()
    assert first["claimed"] == 10 and w.active_count == 1
    second = await w.run_once()
    assert second["claimed"] is None and w.active_count == 1
    release.set()
    await w.drain()
    await asyncio.sleep(0)
    assert started == [10]


async def test_claim_conflict_is_not_a_failure(monkeypatch):
    """CAS 领取失败（别人先领）只返回 NOT_CLAIMED，任务正常结束、槽位释放。"""
    async def run(run_id, **_kw):
        return {"result": "NOT_CLAIMED", "code": "ALREADY_CLAIMED"}

    w = _worker(monkeypatch, FakeRuntime(), _candidates(claimable=[7]), run_fn=run)
    out = await w.run_once()
    assert out["claimed"] == 7
    await asyncio.sleep(0)
    await w.drain()
    await asyncio.sleep(0)
    assert w.active_count == 0


async def test_recovery_runs_while_a_long_task_is_active(monkeypatch):
    """忙着一个长任务时，恢复扫描仍必须能发现并收敛其他残留。"""
    release = asyncio.Event()
    recovered: list[int] = []

    async def run(_run_id, **_kw):
        await release.wait()
        return {"result": "DONE"}

    def recover(run_id, *, runtime):
        recovered.append(run_id)
        return {"result": "RECOVERED"}

    w = _worker(monkeypatch, FakeRuntime(), _candidates(claimable=[10]),
                run_fn=run, recover_fn=recover)
    await w.run_once()
    assert w.active_count == 1
    monkeypatch.setattr(w, "_candidates_fn", _candidates(claimable=[], recoverable=[99]))
    out = await w.run_once()
    assert recovered == [99] and out["recovered"] == ["RECOVERED"]
    release.set()
    await w.drain()


async def test_stop_drains_bounded_and_cancels_local_task(monkeypatch):
    """受控停止：限时等待后取消本地执行（远端结果未知留给恢复者）。"""
    async def run(_run_id, **_kw):
        await asyncio.sleep(10)
        return {"result": "DONE"}

    w = _worker(monkeypatch, FakeRuntime(), _candidates(claimable=[5]),
                run_fn=run, stop_timeout=0.05)
    await w.run_once()
    assert w.active_count == 1
    w.request_stop()
    await w.drain()
    await asyncio.sleep(0)
    assert w.active_count == 0


def test_process_owner_has_unique_suffix():
    a = ops_worker.process_owner("svc:diagnose")
    b = ops_worker.process_owner("svc:diagnose")
    assert a.startswith("svc:diagnose-") and a != b


def test_missing_worker_id_fails_loud():
    class Settings:
        ops_worker_id = ""

    with pytest.raises(RuntimeError, match="mall.ops.worker-id"):
        ops_worker.validate_worker_id(Settings())


# ---------------- schema 自检：过程可见性必须用 writer 连接 ----------------

class _FakeCursor:
    def __init__(self, log):
        self.log = log
        self._last = None

    def execute(self, sql, params=None):
        self.log.append((" ".join(str(sql).split()), params))
        # 列检查返回必需列数；过程检查返回 1；SELECT 1 返回 ok
        if "information_schema.columns" in sql:
            self._last = {"n": len(ops_worker.REQUIRED_RUN_COLUMNS)}
        elif "information_schema.routines" in sql:
            self._last = {"n": 1}
        else:
            self._last = {"ok": 1}

    def fetchone(self):
        return self._last

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _FakeConn:
    def __init__(self):
        self.log = []

    def cursor(self):
        return _FakeCursor(self.log)

    def close(self):
        pass


def test_validate_schema_checks_procedure_on_writer_not_reader(monkeypatch):
    """reader 没有 EXECUTE ⇒ information_schema.routines 对它隐藏过程；自检必须走 writer。"""
    from types import SimpleNamespace
    reader, writer = _FakeConn(), _FakeConn()
    monkeypatch.setattr(ops_worker, "_db_config", lambda settings: object())
    monkeypatch.setattr(ops_worker.db_ops, "open_reader", lambda cfg: reader)
    monkeypatch.setattr(ops_worker.db_ops, "open_writer", lambda cfg: writer)

    ops_worker.validate_schema(SimpleNamespace(ops_db_name="mall"))

    reader_sql = " | ".join(s for s, _ in reader.log)
    writer_sql = " | ".join(s for s, _ in writer.log)
    assert "information_schema.columns" in reader_sql
    assert "information_schema.routines" not in reader_sql
    assert "information_schema.routines" in writer_sql


async def test_drain_timeout_override_lets_long_task_finish():
    """--once 用 330s 覆盖停止超时：drain(timeout) 必须等任务自然结束，⛔ 半路取消。"""
    w = ops_worker.DiagnosisWorker(
        runtime=FakeRuntime(),
        candidates_fn=lambda: ops_worker.WorkerCandidates(claimable=[], queue_expired=[], recoverable=[]),
        executor_factory=lambda: (lambda messages: "{}"), usage_getter=lambda: None,
        model_version="it", cancel_check_factory=lambda run_id: (lambda: False),
        max_concurrent=1, scan_interval=0.01, stop_timeout=0.01)
    finished = {"v": False}

    async def slow():
        await asyncio.sleep(0.15)
        finished["v"] = True

    w._active.add(asyncio.create_task(slow()))
    await w.drain(timeout=2)
    assert finished["v"] is True
