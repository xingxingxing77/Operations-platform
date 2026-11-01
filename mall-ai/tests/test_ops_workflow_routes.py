# -*- coding: utf-8 -*-
"""运营工作流 HTTP 接口（`app/routes_ops.py`）的测试。

- 零服务档（永远跑；替身注入 `app.state.ops_workflow_gateway`，不连数据库）：
  ① 契约形状——建 run 202 + `Location` + 回显（run_no/total_steps/actor）、列表、详情、tick 回显；
  ② 未登录 401——四个接口缺票全 401、坏票 401；
  ③ 未知 run 404、场景未登记 400、`step_params` 形状错 400；
  ④ 身份只从会话取——请求体自报的 `actor`/`created_by` 被丢弃，回显 actor = 票会话；
  ⑤ 数据库不可用 ⇒ 503（真门 + 连不上的端口都会转换，不返回 500，响应不带 DSN/口令）。
- 真库档（未设 `MALL_OPS_TEST_MYSQL` 时 skip；临时库启动：`bash .qoder-tmp/m3/ops_testdb.sh up`，
  一次性容器含工作流两表；venv 禁止安装 cryptography ⇒ DSN 用 mysql_native_password 专用账号）：
  ⑥ incident 不存在 404；⑦ 建 run 后所有步骤 PENDING（HTTP 读口 + 直连库双重核对）；
  ⑧ tick 后返回 `ACTION_DISABLED`（S1 未启用）且没有 plan 行、步骤仍 PENDING（完全不写）；
  ⑨ 反复 tick 幂等（对所有活动 run 各推一步 × 两轮）。

本文件不出现任何口令字面量（DSN 全走环境变量）；直连库只用 DSN 里的账号。
"""

from __future__ import annotations

import os

import httpx
import pymysql
import pytest

import app.routes_ops as routes_ops
from app import db_ops, ops_workflow as wf
from app import ops_workflow_runner as runner
from app import ops_workflow_store as store
from conftest import GOOD_TICKET, INTERNAL_TOKEN, SESSION_ID

TEST_URL_ENV = "MALL_OPS_TEST_MYSQL"

SCENARIO = "cancel_paid_partially_shipped_order"

# 六个步骤的固定清单：与 ops_workflow.SCENARIO_STEPS 逐字对齐
STEP_ACTIONS = ("execute_approved_refund", "return_coupon_by_order",
                "reconcile_member_integration", "reconcile_stock_lock_ledger",
                "close_paid_order", "close_refund_request")


# ---------------------------------------------------------------------------
# 零服务档：替身 + HTTP 测试辅助
# ---------------------------------------------------------------------------

class _FakeGateway:
    """零服务档替身：四个方法与 `_DbWorkflowGateway` 接口相同（create/list_runs/load/tick）。

    指定的 `missing_incident` ⇒ 抛 `WorkflowNotFound`，用于模拟 "incident 不存在"。
    """

    def __init__(self, *, missing_incident: int | None = None):
        self.runs: dict[int, dict] = {}
        self.steps: dict[int, list[dict]] = {}
        self.created: list[tuple] = []
        self.ticks: list[tuple] = []
        self._missing_incident = missing_incident
        self._next = 1

    def create(self, *, incident_id: int, order_id: int, scenario: str) -> tuple[int, str]:
        if incident_id == self._missing_incident:
            raise routes_ops.WorkflowNotFound(f"incident {incident_id} 不存在")
        run_id = self._next
        self._next += 1
        run_no = f"WF-20261019-FAKE{run_id:02d}"
        self.runs[run_id] = {
            "id": run_id, "run_no": run_no, "incident_id": incident_id, "order_id": order_id,
            "scenario": scenario, "status": wf.RUN_RUNNING, "current_step": 0,
            "total_steps": 6, "outcome_code": None,
            "create_time": "2026-10-19T10:00:00", "finished_at": None}
        self.steps[run_id] = [
            {"step_no": no, "action_id": action, "status": wf.STEP_PENDING,
             "plan_id": None, "execution_id": None,
             "idempotency_key": f"{run_no}:{no}:scope", "outcome_code": None,
             "error_code": None, "error_msg": None, "verify_result": None,
             "started_at": None, "finished_at": None}
            for no, action in enumerate(STEP_ACTIONS, start=1)]
        self.created.append((incident_id, order_id, scenario))
        return run_id, run_no

    def list_runs(self) -> list[dict]:
        return [dict(r) for r in self.runs.values()]

    def load(self, run_id: int) -> tuple[dict, list[dict]]:
        if run_id not in self.runs:
            raise routes_ops.WorkflowNotFound(f"run {run_id} 不存在")
        return dict(self.runs[run_id]), [dict(s) for s in self.steps[run_id]]

    def tick(self, run_id: int, step_params: dict[int, dict]):
        if run_id not in self.runs:
            raise routes_ops.WorkflowNotFound(f"run {run_id} 不存在")
        self.ticks.append((run_id, dict(step_params)))
        return runner.TickOutcome(runner.TICK_ACTION_DISABLED, 1, "假件：S1 未启用")


async def _req(app, method: str, path: str, *, ticket=GOOD_TICKET, json_body=None,
               headers=None):
    """走真 ASGI 一发，返回 (status, json_body|None, headers)。headers 可叠加自定义头。"""
    h = {} if ticket is None else {"X-AI-Ticket": ticket}
    if headers:
        h.update(headers)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        r = await c.request(method, path, headers=h, json=json_body)
        try:
            body = r.json()
        except Exception:  # noqa: BLE001 —— 空体/非 JSON 一律 None，由调用方断状态码
            body = None
        return r.status_code, body, dict(r.headers)


def _app_with(build_app, gateway, **kwargs) -> object:
    """在 build_app 产物上挂替身网关；kwargs 透传（如 valid=False 模拟坏票）。"""
    app = build_app(**kwargs)
    app.state.ops_workflow_gateway = gateway
    return app


# ① 契约形状 ------------------------------------------------------------------

async def test_create_returns_202_with_location_and_session_actor(build_app):
    """建 run 返回 202 + Location + 回显；请求体自报身份被丢弃（actor 取自票会话）。"""
    gate = _FakeGateway()
    app = _app_with(build_app, gate)
    status, body, headers = await _req(
        app, "POST", "/ops/workflows",
        json_body={"incident_id": 88, "order_id": 1024, "scenario": SCENARIO,
                   # 请求体自报身份：必须被 extra="ignore" 丢弃
                   "actor": "self-reported", "created_by": "attacker"})

    assert status == 202
    assert headers.get("location") == "/ops/workflows/1"
    assert body["code"] == 200 and body["message"] == "accepted"
    data = body["data"]
    assert data["run_id"] == 1 and data["run_no"] == "WF-20261019-FAKE01"
    assert data["scenario"] == SCENARIO and data["total_steps"] == 6
    assert data["actor"] == SESSION_ID, "actor 必须只从会话取（⛔ 请求体自报）"
    assert gate.created == [(88, 1024, SCENARIO)]


async def test_create_defaults_scenario_and_accepts_step_params_shape(build_app):
    """scenario 缺省 = 唯一在册场景；step_params 形状合法时照常接受（建 run 接口只验形状）。"""
    gate = _FakeGateway()
    app = _app_with(build_app, gate)
    status, body, _ = await _req(app, "POST", "/ops/workflows",
                                 json_body={"incident_id": 88, "order_id": 1024,
                                            "step_params": {"1": {"apply_id": "321"},
                                                            "5": {"expect_status": "1"}}})
    assert status == 202
    assert body["data"]["scenario"] == SCENARIO


async def test_list_runs_returns_projection(build_app):
    gate = _FakeGateway()
    app = _app_with(build_app, gate)
    await _req(app, "POST", "/ops/workflows", json_body={"incident_id": 88, "order_id": 1024})
    status, body, _ = await _req(app, "GET", "/ops/workflows")
    assert status == 200 and body["code"] == 200
    runs = body["data"]["runs"]
    assert len(runs) == 1 and runs[0]["run_no"] == "WF-20261019-FAKE01"
    assert runs[0]["status"] == wf.RUN_RUNNING and runs[0]["total_steps"] == 6
    # 恢复三件套不出现在运营面投影里
    assert not {"recovery_owner", "recovery_lease_until", "fence"} & set(runs[0])


async def test_detail_returns_run_and_steps(build_app):
    gate = _FakeGateway()
    app = _app_with(build_app, gate)
    _, created, headers = await _req(app, "POST", "/ops/workflows",
                                     json_body={"incident_id": 88, "order_id": 1024})
    run_id = created["data"]["run_id"]
    status, body, _ = await _req(app, "GET", f"/ops/workflows/{run_id}")
    assert status == 200
    assert body["data"]["run"]["run_no"] == "WF-20261019-FAKE01"
    steps = body["data"]["steps"]
    assert [s["step_no"] for s in steps] == [1, 2, 3, 4, 5, 6]
    assert [s["action_id"] for s in steps] == list(STEP_ACTIONS)
    assert all(s["status"] == wf.STEP_PENDING for s in steps)
    assert all(s["idempotency_key"].startswith("WF-20261019-FAKE01:") for s in steps)


async def test_tick_echoes_runner_outcome(build_app):
    gate = _FakeGateway()
    app = _app_with(build_app, gate)
    _, created, _ = await _req(app, "POST", "/ops/workflows",
                               json_body={"incident_id": 88, "order_id": 1024})
    run_id = created["data"]["run_id"]
    status, body, _ = await _req(app, "POST", f"/ops/workflows/{run_id}/tick",
                                 json_body={"step_params": {"1": {"apply_id": "321"}}})
    assert status == 200 and body["code"] == 200
    data = body["data"]
    assert data["run_id"] == run_id and data["kind"] == runner.TICK_ACTION_DISABLED
    assert data["step_no"] == 1 and data["actor"] == SESSION_ID
    assert gate.ticks == [(run_id, {1: {"apply_id": "321"}})], "tick 必须原样收到整形步号参数"


# ② 未登录 401 ----------------------------------------------------------------

@pytest.mark.parametrize("method,path,payload", [
    # 鉴权在处理器内（与 /ops/diagnose 同形）⇒ 401 用例要发合法体（畸形体会先触发 422）
    ("POST", "/ops/workflows", {"incident_id": 88, "order_id": 1024}),
    ("GET", "/ops/workflows", None),
    ("GET", "/ops/workflows/1", None),
    ("POST", "/ops/workflows/1/tick", {}),
])
async def test_missing_ticket_is_401_on_every_endpoint(build_app, method, path, payload):
    app = _app_with(build_app, _FakeGateway())
    status, body, _ = await _req(app, method, path, ticket=None, json_body=payload)
    assert status == 401, f"{method} {path} 缺票必须 401，实得 {status}"
    assert body["code"] == 40101  # TICKET_EXPIRED_CODE：401 只表达"票要重换"


async def test_invalid_ticket_is_401(build_app):
    app = _app_with(build_app, _FakeGateway(), valid=False)
    status, _, _ = await _req(app, "POST", "/ops/workflows",
                              json_body={"incident_id": 88, "order_id": 1024})
    assert status == 401


# ② bis 服务轨（mall-admin 代理转发）------------------------------------------------

async def test_internal_token_service_track_with_trusted_actor_header(build_app):
    """服务轨：内网令牌有效 ⇒ 免票；actor 取 X-Mall-Actor 头（仅令牌有效时采信）。"""
    gate = _FakeGateway()
    app = _app_with(build_app, gate)
    status, body, _ = await _req(app, "POST", "/ops/workflows",
                                 ticket=None,
                                 headers={"X-Mall-Internal-Token": INTERNAL_TOKEN,
                                          "X-Mall-Actor": "admin:123"},
                                 json_body={"incident_id": 88, "order_id": 1024})
    assert status == 202
    assert body["data"]["actor"] == "admin:123", "服务轨 actor = 转发的会话身份"


async def test_internal_token_without_actor_header_defaults_to_service_actor(build_app):
    app = _app_with(build_app, _FakeGateway())
    status, body, _ = await _req(app, "POST", "/ops/workflows", ticket=None,
                                 headers={"X-Mall-Internal-Token": INTERNAL_TOKEN},
                                 json_body={"incident_id": 88, "order_id": 1024})
    assert status == 202
    assert body["data"]["actor"] == "svc:admin-proxy"


async def test_invalid_internal_token_is_401_even_with_a_valid_ticket(build_app):
    """fail-closed：令牌存在但错误 ⇒ 401，不允许退回票通道绕行（即使票本身有效）。"""
    gate = _FakeGateway()
    app = _app_with(build_app, gate, valid=True)
    status, _, _ = await _req(app, "POST", "/ops/workflows", ticket=GOOD_TICKET,
                              headers={"X-Mall-Internal-Token": INTERNAL_TOKEN + "-wrong"},
                              json_body={"incident_id": 88, "order_id": 1024})
    assert status == 401


# ③ 404 / 400 -----------------------------------------------------------------

async def test_unknown_run_is_404_on_detail_and_tick(build_app):
    app = _app_with(build_app, _FakeGateway())
    for method, path in (("GET", "/ops/workflows/999"), ("POST", "/ops/workflows/999/tick")):
        status, body, _ = await _req(app, method, path, json_body={} if method == "POST" else None)
        assert status == 404, f"{method} {path} 应 404，实得 {status}"
        assert body["code"] == routes_ops.WORKFLOW_NOT_FOUND_CODE


async def test_unknown_scenario_is_400(build_app):
    app = _app_with(build_app, _FakeGateway())
    status, body, _ = await _req(app, "POST", "/ops/workflows",
                                 json_body={"incident_id": 88, "order_id": 1024,
                                            "scenario": "not_a_scenario"})
    assert status == 400 and body["code"] == routes_ops.WORKFLOW_BAD_REQUEST_CODE
    assert "场景未登记" in body["message"]


@pytest.mark.parametrize("bad", [{"x": {"a": 1}}, {"0": {"a": 1}}, {"1": "not-an-object"},
                                 {"1": {}}, {"1": None}])
async def test_bad_step_params_shape_is_400(build_app, bad):
    """校验规则与 CLI 一致：键必须是正整数步号、值必须是非空对象（不猜测、不补全）。"""
    app = _app_with(build_app, _FakeGateway())
    for method, path in (("POST", "/ops/workflows"), ("POST", "/ops/workflows/1/tick")):
        status, body, _ = await _req(app, method, path,
                                     json_body={"incident_id": 88, "order_id": 1024,
                                                "step_params": bad})
        assert status == 400, f"{method} step_params={bad} 应 400，实得 {status}"
        assert body["code"] == routes_ops.WORKFLOW_BAD_REQUEST_CODE


# ⑤ DB 不可用 ⇒ 503（不是 500）--------------------------------------------------

async def test_db_unavailable_is_503_not_500(build_app):
    """真门 + 连不上的端口：DbError/pymysql 异常一律转换为 503，不返回 500，响应不含 DSN/口令。"""
    cfg = db_ops.DbConfig(host="127.0.0.1", port=1, database="mall_it",
                          reader_password="irrelevant", writer_password="irrelevant")
    app = _app_with(build_app, routes_ops._DbWorkflowGateway(cfg))
    status, body, _ = await _req(app, "POST", "/ops/workflows",
                                 json_body={"incident_id": 88, "order_id": 1024})
    assert status == 503 and body["code"] == routes_ops.WORKFLOW_DB_UNAVAILABLE_CODE
    assert "irrelevant" not in body["message"], "⛔ 口令不许进响应"


# ⑤bis 创建闸锁：GET_LOCK 把「查活动 run + 插入」对并发创建者变成原子段（修 TOCTOU）----

class _ScriptedConn:
    """按剧本出行的假连接：每个 cursor() 消耗剧本里的下一组 fetchone 行；execute 全量留痕。"""

    def __init__(self, script: list[list[dict]], executed: list[tuple[str, object]]):
        self._script = script
        self._executed = executed

    def cursor(self):
        conn = self

        class _Cur:
            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

            def execute(self, sql, params=None):
                conn._executed.append((" ".join(sql.split()), params))

            def fetchone(self):
                rows = conn._script.pop(0) if conn._script else []
                return rows[0] if rows else None

        return _Cur()

    def close(self):
        pass


def _patch_db(monkeypatch, reader_script: list[list[dict]], executed: list) -> list:
    """替掉 db_ops.open_reader/open_writer 与 store.create_run：create() 全程不碰真库。"""
    created = []

    def fake_create_run(writer, *, incident_id, order_id, scenario):
        created.append((incident_id, order_id, scenario))
        return 77, "WR-20261101-77"

    monkeypatch.setattr(db_ops, "open_reader",
                        lambda cfg: _ScriptedConn(reader_script, executed))
    monkeypatch.setattr(db_ops, "open_writer", lambda cfg: type("_W", (), {"close": lambda self: None})())
    monkeypatch.setattr(store, "create_run", fake_create_run)
    return created


def test_db_gateway_create_serializes_check_and_insert_via_named_lock(monkeypatch):
    """创建闸锁次序：GET_LOCK 先于活动 run 检查、RELEASE_LOCK 在 create_run 之后——
    「查 + 插」对并发创建者原子（2026-11-01 批⑤修 TOCTOU；变异 = 摘 GET_LOCK ⇒ 本用例红）。"""
    executed: list = []
    created = _patch_db(monkeypatch, [
        [{"id": 88}],            # incident 存在
        [{"got": 1}],            # GET_LOCK 成功
        [None],                  # 持锁复查：无活动 run
        [{"released": 1}],       # RELEASE_LOCK
    ], executed)
    gateway = routes_ops._DbWorkflowGateway(
        db_ops.DbConfig(host="127.0.0.1", port=1, database="mall_it",
                        reader_password="x", writer_password="x"))
    run_id, run_no = gateway.create(incident_id=88, order_id=1024, scenario="PAY_ORDER_MISMATCH")
    assert (run_id, run_no) == (77, "WR-20261101-77")
    assert created == [(88, 1024, "PAY_ORDER_MISMATCH")]
    sqls = [sql for sql, _ in executed]
    get_lock_i = next(i for i, s in enumerate(sqls) if "GET_LOCK" in s)
    active_i = next(i for i, s in enumerate(sqls) if "ops_workflow_run" in s)
    release_i = next(i for i, s in enumerate(sqls) if "RELEASE_LOCK" in s)
    assert get_lock_i < active_i < release_i
    lock_name = executed[get_lock_i][1][0]
    assert lock_name == "ops_workflow_run_create:88"
    # 活动 run 检查在锁内复查（等待期里上一个创建者可能刚建成）
    assert executed[active_i][1][0] == 88


def test_db_gateway_create_lock_busy_is_conflict_without_insert(monkeypatch):
    """负向：锁等待超时（got=0）⇒ WorkflowConflict，⛔ 继续查活动 run 或插入、⛔ 误放 RELEASE_LOCK。"""
    executed: list = []
    created = _patch_db(monkeypatch, [
        [{"id": 88}],            # incident 存在
        [{"got": 0}],            # GET_LOCK 超时
    ], executed)
    gateway = routes_ops._DbWorkflowGateway(
        db_ops.DbConfig(host="127.0.0.1", port=1, database="mall_it",
                        reader_password="x", writer_password="x"))
    with pytest.raises(routes_ops.WorkflowConflict):
        gateway.create(incident_id=88, order_id=1024, scenario="PAY_ORDER_MISMATCH")
    assert created == []
    sqls = [sql for sql, _ in executed]
    assert not any("RELEASE_LOCK" in s for s in sqls), "未持锁不得放 RELEASE_LOCK"
    assert not any("ops_workflow_run" in s for s in sqls), "⛔ 未获锁不得进插入路径"


# ---------------------------------------------------------------------------
# 真库档
# ---------------------------------------------------------------------------

def _url() -> str:
    return (os.environ.get(TEST_URL_ENV) or "").strip()


def _direct_conn():
    """测试直连（用 DSN 里的账号；不走 TLS——专用账号用 mysql_native_password，venv 禁止安装 cryptography）。"""
    url = _url()
    assert url, "缺 MALL_OPS_TEST_MYSQL"
    parts = url.split("://", 1)[1]
    creds, hostpart = parts.split("@", 1)
    user, pwd = creds.split(":", 1)
    hostport, db = hostpart.split("/", 1)
    host, port = hostport.split(":", 1)
    assert db != "mall", "⛔ 拒绝指向 mall 现库（评测事实源）"
    return pymysql.connect(host=host, port=int(port), user=user, password=pwd, database=db,
                           charset="utf8mb4", autocommit=True,
                           cursorclass=pymysql.cursors.DictCursor)


def _install_real_gateway(app) -> None:
    cfg = db_ops.DbConfig.from_mysql_url(_url())
    app.state.ops_workflow_gateway = routes_ops._DbWorkflowGateway(cfg)


def _insert_incident(conn, *, tag: str) -> int:
    with conn.cursor() as cur:
        cur.execute(
            "INSERT INTO ops_incident (incident_no, fingerprint, type, title, detected_at)"
            " VALUES (%s, %s, %s, %s, NOW())",
            (f"INC-20261019-{tag}", f"IT:{tag}:oms_order", "PAY_ORDER_MISMATCH", "IT 造事件"))
        return int(cur.lastrowid)


def _plan_count(conn, incident_id: int) -> int:
    with conn.cursor() as cur:
        cur.execute("SELECT COUNT(*) AS n FROM ops_repair_plan WHERE incident_id=%s",
                    (incident_id,))
        return int(cur.fetchone()["n"])


def _cleanup(conn, incident_ids: list[int], run_ids: list[int]) -> None:
    with conn.cursor() as cur:
        for incident_id in incident_ids:
            cur.execute("DELETE FROM ops_repair_execution WHERE plan_id IN"
                        " (SELECT id FROM (SELECT id FROM ops_repair_plan"
                        "  WHERE incident_id=%s) x)", (incident_id,))
            cur.execute("DELETE FROM ops_repair_plan WHERE incident_id=%s", (incident_id,))
        for run_id in run_ids:
            cur.execute("DELETE FROM ops_workflow_step WHERE run_id=%s", (run_id,))
            cur.execute("DELETE FROM ops_workflow_run WHERE id=%s", (run_id,))
        for incident_id in incident_ids:
            cur.execute("DELETE FROM ops_incident WHERE id=%s", (incident_id,))


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
async def test_incident_missing_404_create_then_all_steps_pending(build_app):
    """⑥⑦：incident 不存在 ⇒ 404；建 run ⇒ 202 + 六步全 PENDING（HTTP 读口与直连库双重核对）。"""
    conn = _direct_conn()
    run_id = None
    incident_id = None
    try:
        incident_id = _insert_incident(conn, tag="W7A")
        order_id = 990201
        app = build_app()
        _install_real_gateway(app)

        # ⑥ incident 不存在 ⇒ 404（不写库：两张表都不应有新行）
        status, body, _ = await _req(app, "POST", "/ops/workflows",
                                     json_body={"incident_id": incident_id + 10 ** 6,
                                                "order_id": order_id})
        assert status == 404 and body["code"] == routes_ops.WORKFLOW_NOT_FOUND_CODE

        # ⑦ 建 run ⇒ 202 + Location；详情六步全 PENDING
        status, body, headers = await _req(app, "POST", "/ops/workflows",
                                           json_body={"incident_id": incident_id,
                                                      "order_id": order_id,
                                                      "scenario": SCENARIO})
        assert status == 202
        run_id = int(body["data"]["run_id"])
        assert body["data"]["run_no"].startswith("WF-")
        assert headers["location"] == f"/ops/workflows/{run_id}"
        assert body["data"]["total_steps"] == 6

        status, detail, _ = await _req(app, "GET", f"/ops/workflows/{run_id}")
        assert status == 200
        assert detail["data"]["run"]["status"] == wf.RUN_RUNNING
        assert detail["data"]["run"]["incident_id"] == incident_id
        assert [s["step_no"] for s in detail["data"]["steps"]] == [1, 2, 3, 4, 5, 6]
        assert all(s["status"] == wf.STEP_PENDING for s in detail["data"]["steps"])

        # 直连库核对，不只信 HTTP 读口
        with conn.cursor() as cur:
            cur.execute("SELECT COUNT(*) AS n, SUM(status=%s) AS pending,"
                        " SUM(action_id=%s) AS s1 FROM ops_workflow_step WHERE run_id=%s",
                        (wf.STEP_PENDING, "execute_approved_refund", run_id))
            row = cur.fetchone()
        assert row == {"n": 6, "pending": 6, "s1": 1}
        with conn.cursor() as cur:
            cur.execute("SELECT status, total_steps FROM ops_workflow_run WHERE id=%s", (run_id,))
            assert cur.fetchone() == {"status": wf.RUN_RUNNING, "total_steps": 6}

        # 列表口也能看见它
        status, listed, _ = await _req(app, "GET", "/ops/workflows")
        assert status == 200
        assert any(r["id"] == run_id for r in listed["data"]["runs"])
    finally:
        if run_id is not None or incident_id is not None:
            _cleanup(conn, [incident_id] if incident_id else [],
                     [run_id] if run_id else [])
        conn.close()


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
async def test_tick_reports_action_disabled_with_zero_writes(build_app):
    """⑧：tick ⇒ ACTION_DISABLED（S3 未启用），且没有 plan 行、该步仍 PENDING。

    沿革：未启用负样本原用 S1（execute_approved_refund），2026-10-28（MO-R9）它按用户口径
    翻 enabled 后改用 S3（reconcile_member_integration，L3 禁令保留）；判据意图不变。
    """
    conn = _direct_conn()
    run_id = None
    incident_id = None
    try:
        incident_id = _insert_incident(conn, tag="W7B")
        app = build_app()
        _install_real_gateway(app)
        status, body, _ = await _req(app, "POST", "/ops/workflows",
                                     json_body={"incident_id": incident_id, "order_id": 990202,
                                                "scenario": SCENARIO})
        assert status == 202
        run_id = int(body["data"]["run_id"])

        # S1/S2 已翻 enabled ⇒ 显式绕行到首个未启用步（S3）
        assert store.advance_step(conn, run_id=run_id, step_no=1,
                                  from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED)
        assert store.advance_step(conn, run_id=run_id, step_no=2,
                                  from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED)

        status, body, _ = await _req(app, "POST", f"/ops/workflows/{run_id}/tick", json_body={})
        assert status == 200
        assert body["data"]["kind"] == runner.TICK_ACTION_DISABLED
        assert body["data"]["step_no"] == 3
        assert "reconcile_member_integration" in body["data"]["detail"]

        # 完全不写：无 plan 行 + 该步仍 PENDING + run 仍 RUNNING
        assert _plan_count(conn, incident_id) == 0
        with conn.cursor() as cur:
            cur.execute("SELECT status FROM ops_workflow_step WHERE run_id=%s AND step_no=3",
                        (run_id,))
            assert cur.fetchone()["status"] == wf.STEP_PENDING
            cur.execute("SELECT status, current_step FROM ops_workflow_run WHERE id=%s", (run_id,))
            assert cur.fetchone() == {"status": wf.RUN_RUNNING, "current_step": 0}
    finally:
        if run_id is not None or incident_id is not None:
            _cleanup(conn, [incident_id] if incident_id else [],
                     [run_id] if run_id else [])
        conn.close()


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
async def test_repeated_ticks_over_all_active_runs_are_idempotent(build_app):
    """⑨ 反复 tick 幂等：对全部活动 run 各推一步 × 两轮 ⇒ 没有 plan 行、步骤仍 PENDING。

    HTTP 接口没有单独的 tick-all 端点（只有三个路径）⇒ 用"对每个活动 run 各发一次 tick"
    模拟一次全量推进；两轮全量推进后数据库状态必须与一轮相同（这就是幂等的定义）。
    """
    conn = _direct_conn()
    incident_a = incident_b = None
    run_a = run_b = None
    try:
        incident_a = _insert_incident(conn, tag="W7C1")
        incident_b = _insert_incident(conn, tag="W7C2")
        app = build_app()
        _install_real_gateway(app)
        for incident_id in (incident_a, incident_b):
            status, body, _ = await _req(app, "POST", "/ops/workflows",
                                         json_body={"incident_id": incident_id,
                                                    "order_id": 990203,
                                                    "scenario": SCENARIO})
            assert status == 202
            if run_a is None:
                run_a = int(body["data"]["run_id"])
            else:
                run_b = int(body["data"]["run_id"])

        # 沿革：本测试原依赖 S1 未启用 ⇒ tick 零写；S1 已翻 enabled（MO-R9，2026-10-28）后
        #   两个 run 都显式绕行 S1/S2，落到首个未启用步（S3）上验证「反复 tick 幂等且零写」。
        for run_id in (run_a, run_b):
            for step_no in (1, 2):
                assert store.advance_step(conn, run_id=run_id, step_no=step_no,
                                          from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED)

        # 一次"全量推进" = 对全部活动 run 各推一步；连续两轮
        for _round in range(2):
            for run_id in (run_a, run_b):
                status, body, _ = await _req(app, "POST", f"/ops/workflows/{run_id}/tick",
                                             json_body={})
                assert status == 200
                assert body["data"]["kind"] == runner.TICK_ACTION_DISABLED

        # 两轮之后：仍是"无 plan 行、S3~S6 四步 PENDING"（与一轮等价）
        assert _plan_count(conn, incident_a) == 0
        assert _plan_count(conn, incident_b) == 0
        for run_id in (run_a, run_b):
            with conn.cursor() as cur:
                cur.execute("SELECT COUNT(*) AS n, SUM(status=%s) AS pending"
                            " FROM ops_workflow_step WHERE run_id=%s",
                            (wf.STEP_PENDING, run_id))
                assert cur.fetchone() == {"n": 6, "pending": 4}
                cur.execute("SELECT status, current_step FROM ops_workflow_run WHERE id=%s",
                            (run_id,))
                assert cur.fetchone() == {"status": wf.RUN_RUNNING, "current_step": 0}
    finally:
        _cleanup(conn, [i for i in (incident_a, incident_b) if i is not None],
                 [r for r in (run_a, run_b) if r is not None])
        conn.close()
