# -*- coding: utf-8 -*-
"""MallOps 网关在 mall-ai 侧的入口（卡 M7 · routes_ops；04 §C0 触发 + §C1 SSE + M12wf 三口）。

白名单两件之一（另一件 = `main.py` 追加 `include_router` 一行）。三组事：

- `POST /ops/diagnose`（04 §D）：服务间触发口。内网令牌 **fail-closed**，比较形制照既有
  internal 口（复用 `main._internal_token_matches`）。P2 允许降级——mall-admin 不直调、由 CLI
  `jobs/ops_diagnose.py --run-id N` 拉起（04 §C0）；本端点因此**只受理 + 派发**，派发挂点
  `app.state.ops_diagnose_dispatch` 可注入（真件由部署面装配，⛔ 本模块不 import `jobs`）。
- `GET /ops/diagnosis/{runId}/events`（04 §C1）：SSE 实时事件流。票据校验走既有
  `resolve_ticket`（04 §A3/§6「复用 AI ticket 形制」）；一次性/60s/二次连接拒绝的判据归前端
  `ops-sse.spec.ts`（卡 M7 步骤 4），本侧只做有效性校验。事件从 `ops_diagnosis_event`
  （03 §3.8）读发；`Last-Event-ID` = seq，断线/进程重启从事件表重放（游标早于最小 seq
  ⇒ 从 0 重放、靠 seq 去重）。
- **M12 跨域工作流三口**（MO-M12wf-7；03 §3.11/§3.12 两表 + 状态机/落库层/编排循环已全绿）：
  `POST /ops/workflows`（建 run，202 + `Location`）/ `GET /ops/workflows`（列 run，只读）/
  `GET /ops/workflows/{id}`（详情 run + steps，只读）/ `POST /ops/workflows/{id}/tick`（推进
  一步，复用 `ops_workflow_runner.tick`）。运营会话 = 一次性票（mall-ai 侧唯一的登录态，
  Java 侧叫 Sa-Token 会话）⇒ **actor 只从会话取，⛔ 请求体自报身份一律忽略**；未登录 ⇒ 401。

🔴 事件**先落库再推流**（v1.5/v1.6 单写者口径）：SSE 端点是"读库重放"，⛔ 不订阅进程内缓冲
（写事件的是 CLI 作业进程，与本服务不是一个进程）。
🔴 帧带 `id:{seq}`：浏览器据 SSE 规范自动在重连时回传 `Last-Event-ID`。
🔴 工作流三口⛔ 不新增任何执行语义：tick 只是 `runner.tick` 的 HTTP 包装——仍**一步一计划**、
仍**每步各自审批**、仍**从不调网关执行口**（执行由人按既有流程触发）。
"""

from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging
from typing import Any, Awaitable, Callable
from uuid import uuid4

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, ConfigDict

from app.ops_events import EVENT_TYPES
from app.ticket import PortalUnreachable, TicketRejected, resolve_ticket

LOGGER = logging.getLogger("mall-ai.routes_ops")

router = APIRouter()

#: 收到即关流的终态事件类型（照 04 §C1 词表：诊断定稿 / run 失败 / run 取消）
TERMINAL_EVENTS: frozenset[str] = frozenset({"diagnosis_completed", "run_failed", "run_cancelled"})

#: 读事件的列与过滤：逐字取 03 §3.8；`event_class = 1` 只发**普通诊断事件**
#: （`event_class=2` 是预算账务事件，不在 §C1 词表里、⛔ 不进 SSE）。`payload` 已是脱敏后 JSON。
_EVENT_SQL = ("SELECT run_id, seq, event_type, agent_id, task_id, payload"
              " FROM ops_diagnosis_event WHERE run_id = %s AND seq > %s AND event_class = 1"
              " ORDER BY seq ASC")

#: SSE 轮询缺省（`ops_sse_poll_interval` / `ops_sse_max_polls` 可注入覆盖，判据据此不起真定时器）
_DEFAULT_POLL_INTERVAL = 1.0
_DEFAULT_MAX_POLLS = 600   # ≈10 分钟上限（对齐诊断租约 600s）；到顶如实关流，⛔ 不无限挂


class DiagnoseBody(BaseModel):
    """`POST /ops/diagnose` 请求体（04 §D：`{"run_id":123}`）。"""

    model_config = ConfigDict(extra="ignore")
    run_id: int


def _internal_token_ok(request: Request) -> bool:
    """内网凭据 fail-closed 校验——**复用** `main._internal_token_matches`（懒 import 避循环）。

    形制与既有四个 internal 口逐字一致（`hmac.compare_digest` + 空 expected/缺头一律不匹配）。
    """
    from app.main import _internal_token_matches
    return _internal_token_matches(request.headers.get("X-Mall-Internal-Token"),
                                   request.app.state.settings.internal_token)


def _unauthorized(trace_id: str) -> JSONResponse:
    from app.main import TICKET_EXPIRED_CODE
    return JSONResponse(
        status_code=401,
        content={"code": TICKET_EXPIRED_CODE, "message": "内部令牌不可用", "data": None},
        headers={"X-Trace-Id": trace_id},
    )


@router.post("/ops/diagnose", response_model=None)
async def ops_diagnose(request: Request, body: DiagnoseBody) -> JSONResponse:
    """服务间触发：受理 run 的诊断（04 §C0/§D）。令牌 fail-closed，⛔ 缺/错一律 401。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        LOGGER.warning("trace_id=%s /ops/diagnose 内部令牌被拒", trace_id)
        return _unauthorized(trace_id)

    dispatch = getattr(request.app.state, "ops_diagnose_dispatch", None)
    if dispatch is None:
        # P2 降级：mall-admin 不直调，诊断由 CLI `jobs/ops_diagnose.py --run-id N` 拉起（04 §C0）
        LOGGER.info("trace_id=%s run_id=%s 受理（P2 降级：派发由 CLI 承担）", trace_id, body.run_id)
        return JSONResponse(status_code=202, headers={"X-Trace-Id": trace_id},
                            content={"code": 200, "message": "accepted",
                                     "data": {"run_id": body.run_id, "dispatch": "cli-p2-degrade"}})

    result = dispatch(body.run_id)
    if asyncio.iscoroutine(result):
        result = await result
    LOGGER.info("trace_id=%s run_id=%s 受理（inline 派发）", trace_id, body.run_id)
    return JSONResponse(status_code=202, headers={"X-Trace-Id": trace_id},
                        content={"code": 200, "message": "accepted",
                                 "data": {"run_id": body.run_id, "dispatch": "inline",
                                          "result": result if isinstance(result, dict) else None}})


def _default_event_source(request: Request) -> Callable[[int, int], list[dict]]:
    """真件：`ops_reader` 读 `ops_diagnosis_event`（03 §3.8）。DB 参数/口令缺位 fail-loud（`DbError`）。"""
    from app import db_ops

    settings = request.app.state.settings
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)

    def fetch(run_id: int, since_seq: int) -> list[dict]:
        conn = db_ops.open_reader(cfg)
        try:
            with conn.cursor() as cur:
                cur.execute(_EVENT_SQL, (run_id, since_seq))
                rows = cur.fetchall()
        finally:
            conn.close()
        return [dict(row) for row in rows]

    return fetch


def _event_source(request: Request) -> Callable[[int, int], list[dict]]:
    """事件源：注入的假件（判据）优先；缺省走真件（ops_reader 读库）。"""
    source = getattr(request.app.state, "ops_events_source", None)
    return source if source is not None else _default_event_source(request)


def _decode_payload(row: dict) -> dict[str, Any]:
    payload = row.get("payload")
    if isinstance(payload, (bytes, bytearray)):
        payload = payload.decode("utf-8")
    if isinstance(payload, str):
        payload = json.loads(payload) if payload else {}
    return dict(payload) if isinstance(payload, dict) else {}


def _frame(row: dict, now_iso: str) -> str:
    """一行 DB 事件 ⇒ 一帧 SSE（`id:{seq}` + `event:{type}` + `data:{json}` + 空行）。"""
    data = _decode_payload(row)
    data.setdefault("runId", int(row["run_id"]))
    data["seq"] = int(row["seq"])
    if row.get("agent_id") and "agentId" not in data:
        data["agentId"] = row["agent_id"]
    if row.get("task_id") and "taskId" not in data:
        data["taskId"] = row["task_id"]
    # 🔴 ts 不在库里（`ops_event_append` 按 v1.5 单写者口径落库时去掉了 seq/ts）⇒ 重放帧的 ts
    #    只能标"读到这一刻"；04 §C1 要求每条事件带 ts，宁可用读数时刻也不省这一格。
    data.setdefault("ts", now_iso)
    event_type = str(row["event_type"])
    if event_type not in EVENT_TYPES:
        # ⛔ 词表外的类型如实照发（丢帧会掩盖写者的越界）+ 留一行警示；04 §C1 词表是冻结清单。
        LOGGER.warning("诊断事件类型不在 §C1 词表：%s（run_id=%s seq=%s）",
                       event_type, row.get("run_id"), row.get("seq"))
    body = json.dumps(data, ensure_ascii=False, default=str)
    return f"id: {int(row['seq'])}\nevent: {event_type}\ndata: {body}\n\n"


@router.get("/ops/diagnosis/{run_id}/events", response_model=None)
async def ops_diagnosis_events(request: Request, run_id: int):
    """SSE 实时流（04 §C1）：票据校验 + 读事件表重放 + `Last-Event-ID` 续传。"""
    from app.main import _reject_ticket, _request_id, _stream_headers

    trace_id = uuid4().hex
    state = request.app.state
    settings = state.settings

    ticket = request.query_params.get("ticket") or ""
    try:
        await resolve_ticket(settings.ticket_secret, state.http, settings.portal_base_url,
                             settings.internal_token, ticket)
    except TicketRejected as exc:
        # 401 在本通道只有一个含义「票要重换」（同 /chat/stream 的 _reject_ticket）
        return _reject_ticket(exc.reason, trace_id)
    except PortalUnreachable as exc:
        # 票通道断属服务侧不可用：本通道没有可降级的内容（SSE 要先把票验过才能读），
        # ⛔ 不伪装成 401「票过期」；返回 503 让前端稍后重试。
        LOGGER.warning("trace_id=%s 诊断流：票通道不可用（%s）⇒ 503", trace_id, type(exc).__name__)
        return JSONResponse(status_code=503, headers={"X-Trace-Id": trace_id},
                            content={"code": 50300, "message": "票通道不可用，请稍后重试", "data": None})

    try:
        since = int(request.headers.get("Last-Event-ID") or 0)
    except ValueError:
        since = 0   # 坏游标 ⇒ 从 0 重放（靠 seq 去重），⛔ 不因一个头把流打死

    source = _event_source(request)
    interval = float(getattr(state, "ops_sse_poll_interval", _DEFAULT_POLL_INTERVAL))
    max_polls = int(getattr(state, "ops_sse_max_polls", _DEFAULT_MAX_POLLS))
    headers = _stream_headers(_request_id(request), trace_id)

    async def stream():
        cursor = since
        polls = 0
        while polls < max_polls:
            rows = source(run_id, cursor)
            if rows:
                for row in rows:
                    seq = int(row["seq"])
                    if seq <= cursor:
                        continue
                    cursor = seq
                    yield _frame(row, dt.datetime.now().isoformat())
                    if row.get("event_type") in TERMINAL_EVENTS:
                        return
            else:
                yield ": keep-alive\n\n"   # SSE 注释帧保活（不触发前端事件）
            polls += 1
            if interval > 0:
                await asyncio.sleep(interval)

    return StreamingResponse(stream(), media_type="text/event-stream", headers=headers)


# ---------------------------------------------------------------------------
# M12 跨域工作流三口（MO-M12wf-7；M12wf 线闭环）
#
# 纸面：Plan1/03 §3.11/§3.12（两表 + 状态机 + 恢复三件套）+ M12 纸面稿 §2 铁律。
# 逻辑层已全绿（状态机 wf-3 / 落库层 wf-4 / 编排循环 wf-5 / CLI wf-6）⇒ 本段只是 HTTP 接线：
#   POST   /ops/workflows          建 run（202 + Location）
#   GET    /ops/workflows          列 run（只读）
#   GET    /ops/workflows/{id}     详情 run + steps（只读）
#   POST   /ops/workflows/{id}/tick 推进一步（复用 runner.tick）
# 🔴 三条口径（承 M12 纸面稿 §2，⛔ 本层不许破）：
#   ① actor 只从会话取（一次性票 = mall-ai 侧登录态），请求体自报身份一律忽略；
#   ② tick ⛔ 不新增执行语义——不调网关执行口、不跳审批、一步一计划；
#   ③ 未启用动作 fail-closed（ACTION_DISABLED ⇒ 该步停住等人，⛔ 编排层代起计划）。
# ---------------------------------------------------------------------------

#: 工作流面自有码位（与主链 40101/40000/42901 及 SSE 的 50300 不撞号）
WORKFLOW_BAD_REQUEST_CODE = 40001       # 场景未登记 / step_params 形状错
WORKFLOW_NOT_FOUND_CODE = 40400         # incident 不存在 / run 不存在
WORKFLOW_CONFLICT_CODE = 40900          # 同一 incident 已有活动 run（03 §3.11 查询兜）
WORKFLOW_DB_UNAVAILABLE_CODE = 50301    # DB 连不上 / 凭据缺位（⛔ 消息不带 DSN 与口令）

#: 唯一在册场景的缺省值（真源 = `ops_workflow.SCENARIO_STEPS`，⛔ 此处不自造第二份）
DEFAULT_WORKFLOW_SCENARIO = "cancel_paid_partially_shipped_order"


class WorkflowNotFound(Exception):
    """工作流口的 404 源：incident 不存在 / run 不存在。"""

    def __init__(self, what: str):
        super().__init__(what)
        self.what = what


class WorkflowConflict(Exception):
    """工作流口的 409 源：同一 incident 已有活动 run（03 §3.11：查询兜，不建部分唯一索引）。"""


class WorkflowDbUnavailable(Exception):
    """工作流口的 503 源：DB 面失败（连接参数缺位 / 连不上 / pymysql 全线）。"""


def _db_failure_types() -> tuple[type[BaseException], ...]:
    """DB 面失败类型（生产与判据同形）：配置缺位 + pymysql 全线（含 1045/1049/1143 等）。"""
    import pymysql.err
    from app import db_ops
    return (db_ops.DbError, pymysql.err.MySQLError)


def _parse_step_params_json(raw: dict[str, Any] | None) -> dict[int, dict[str, Any]]:
    """JSON 版 `步号:键=值`：`{"1": {"apply_id": 321}}` ⇒ `{1: {"apply_id": 321}}`。

    形状律与 CLI 的 `_parse_step_params`（jobs/ops_workflow.py）同族：键必须正整数步号、
    值必须非空对象；⛔ 不猜类型、不补缺省。形状错 ⇒ `ValueError`（路由译 400，⛔ 不当 500）。
    """
    out: dict[int, dict[str, Any]] = {}
    for key, value in (raw or {}).items():
        if not key.isdigit() or int(key) <= 0:
            raise ValueError(f"step_params 的键应为正整数步号，实际：{key!r}")
        if not isinstance(value, dict) or not value:
            raise ValueError(f"step_params[{key}] 应为非空对象（键=参数名），实际：{value!r}")
        out[int(key)] = dict(value)
    return out


class _DbWorkflowGateway:
    """工作流 HTTP 口 ↔ 落库层的接缝（判据注入假件即整体换掉本类）。

    形制照 SSE 事件源（`_default_event_source`）：DSN 走 `db_ops.DbConfig.from_env`
    （口令 fail-loud），读走 ops_reader、写走 ops_writer —— 与 G-88~G-97 的账号分工逐字对齐。
    ⛔ 本类不 import `jobs`：CLI 是过程入口、HTTP 是运营入口，两条都⛔不调网关执行口。
    🔴 读投影是 **HTTP 面自有列集**（⛔ 不是编排视图——那是 `store.load` 的 RunView/StepView，
    给 next_move 用的）；运营面要看得见 outcome/error/时间，列清单照 03 §3.11/§3.12。
    """

    #: run 读投影（03 §3.11；恢复三件套 recovery_owner/lease/fence 是扫描器机械，⛔ 不进运营面）
    _RUN_COLUMNS = ("id", "run_no", "incident_id", "order_id", "scenario", "status",
                    "current_step", "total_steps", "outcome_code", "create_time", "finished_at")
    #: step 读投影（03 §3.12；幂等键回显 ⇒ 重放/对账可溯源）
    _STEP_COLUMNS = ("step_no", "action_id", "status", "plan_id", "execution_id",
                     "idempotency_key", "outcome_code", "error_code", "error_msg",
                     "verify_result", "started_at", "finished_at")

    def __init__(self, cfg):
        self._cfg = cfg

    @staticmethod
    def _jsonable(row: dict) -> dict:
        """投影行 ⇒ JSON 安全：DATETIME ⇒ ISO 串。

        🔴 必须做：`JSONResponse` 不带 `default=str`（starlette 原样），datetime 裸奔会 500
        （SSE 那边是手写 `json.dumps(default=str)` 才没暴露这个问题）。
        """
        return {k: (v.isoformat() if isinstance(v, dt.datetime) else v) for k, v in row.items()}

    # -- 建：incident 存在门 + 活动 run 唯一门（03 §3.11）+ store.create_run ---------------
    def create(self, *, incident_id: int, order_id: int, scenario: str) -> tuple[int, str]:
        from app import db_ops, ops_workflow as wf, ops_workflow_store as store
        try:
            reader = db_ops.open_reader(self._cfg)
            try:
                with reader.cursor() as cur:
                    cur.execute("SELECT id FROM ops_incident WHERE id = %s", (incident_id,))
                    if cur.fetchone() is None:
                        raise WorkflowNotFound(f"incident {incident_id} 不存在")
                    # 03 §3.11：⛔ 一 incident 同时只许一个活动 run —— 编排层在读时判、查询兜
                    # （ops_reader 对两表都有 SELECT：G-01 / G-88）
                    cur.execute("SELECT id FROM ops_workflow_run"
                                " WHERE incident_id = %s AND status IN (%s, %s) ORDER BY id LIMIT 1",
                                (incident_id, wf.RUN_RUNNING, wf.RUN_STEP_VERIFYING))
                    if cur.fetchone() is not None:
                        raise WorkflowConflict(
                            f"incident {incident_id} 已有活动 run（一 incident 一活动 run，03 §3.11）")
            finally:
                reader.close()
            writer = db_ops.open_writer(self._cfg)
            try:
                return store.create_run(writer, incident_id=incident_id,
                                        order_id=order_id, scenario=scenario)
            finally:
                writer.close()
        except (WorkflowNotFound, WorkflowConflict):
            raise
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(f"{type(exc).__name__}") from exc

    # -- 读：列 run / 详情（run + steps）---------------------------------------------------
    def list_runs(self) -> list[dict]:
        from app import db_ops
        try:
            conn = db_ops.open_reader(self._cfg)
            try:
                with conn.cursor() as cur:
                    cur.execute(f"SELECT {', '.join(self._RUN_COLUMNS)} FROM ops_workflow_run"
                                " ORDER BY id DESC")
                    return [self._jsonable(dict(row)) for row in cur.fetchall()]
            finally:
                conn.close()
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(f"{type(exc).__name__}") from exc

    def load(self, run_id: int) -> tuple[dict, list[dict]]:
        from app import db_ops
        try:
            conn = db_ops.open_reader(self._cfg)
            try:
                with conn.cursor() as cur:
                    cur.execute(f"SELECT {', '.join(self._RUN_COLUMNS)} FROM ops_workflow_run"
                                " WHERE id = %s", (run_id,))
                    row = cur.fetchone()
                    if row is None:
                        raise WorkflowNotFound(f"run {run_id} 不存在")
                    cur.execute(f"SELECT {', '.join(self._STEP_COLUMNS)} FROM ops_workflow_step"
                                " WHERE run_id = %s ORDER BY step_no", (run_id,))
                    steps = [self._jsonable(dict(r)) for r in cur.fetchall()]
            finally:
                conn.close()
        except WorkflowNotFound:
            raise
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(f"{type(exc).__name__}") from exc
        return self._jsonable(dict(row)), steps

    # -- 推进一步：复用 runner.tick（⛔ 不新增任何执行语义）---------------------------------
    def tick(self, run_id: int, step_params: dict[int, dict[str, Any]]):
        from app import db_ops, ops_workflow_runner as runner, ops_workflow_store as store
        try:
            conn = db_ops.open_writer(self._cfg)
            try:
                return runner.tick(conn, run_id, step_params)
            finally:
                conn.close()
        except store.StoreError as exc:
            # store 的"行不存在"是本口唯一的 404 源；其余 StoreError（列白名单等）是服务侧缺陷
            # ⇒ 原样上抛（500），⛔ 不捂成 404
            if str(exc).startswith("run 不存在"):
                raise WorkflowNotFound(str(exc)) from exc
            raise
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(f"{type(exc).__name__}") from exc


def _workflow_gateway(request: Request):
    """工作流门：注入的假件（判据）优先；缺省装配真件（DSN 走 `MALL_OPS_*`，口令 fail-loud）。"""
    gate = getattr(request.app.state, "ops_workflow_gateway", None)
    if gate is not None:
        return gate
    from app import db_ops
    settings = request.app.state.settings
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    return _DbWorkflowGateway(cfg)


async def _resolve_workflow_session(request: Request, trace_id: str):
    """运营会话解析（**双轨**）：① 服务轨 = 内网令牌（mall-admin 工作流代理口转发，MO-M12wf-9）；
    ② 人工轨 = 一次性票（`X-AI-Ticket`；mall-ai 侧唯一的直接登录态）。

    返回 `(grant, None)`；被拒/通道断返回 `(None, JSONResponse)`。
    🔴 actor 两轨都有可信来源：服务轨取 `X-Mall-Actor` 头（**仅在内网令牌有效时采信**，
    ⛔ 无令牌时该头不读——伪造请求体/头的"自报身份"一律无效）；人工轨取票的 `sessionId`。
    ⚠️ 形状注记：鉴权在处理器内（与 `/ops/diagnose` 同形）⇒ 匿名 + **合法体** ⇒ 401；
       匿名 + 畸形体 ⇒ 422（pydantic 先跑）。本面是内网口，端点存在性非秘密，按此形制。
    """
    from app.main import _internal_token_matches, _reject_ticket
    from app.ticket import Grant, PortalUnreachable, TicketRejected, resolve_ticket

    got_token = request.headers.get("X-Mall-Internal-Token")
    if got_token:
        # 服务轨：令牌在场 ⇒ 必须匹配（fail-closed，⛔ 令牌错了不许落回票通道绕行）
        if not _internal_token_matches(got_token, request.app.state.settings.internal_token):
            LOGGER.warning("trace_id=%s 工作流口：内网令牌不匹配 ⇒ 401", trace_id)
            return None, _reject_ticket("internal-token-mismatch", trace_id)
        actor = request.headers.get("X-Mall-Actor") or "svc:admin-proxy"
        return Grant(member_id=0, session_id=actor, scope=("ops",), expires_in=0), None

    settings = request.app.state.settings
    try:
        grant, _via = await resolve_ticket(
            settings.ticket_secret, request.app.state.http, settings.portal_base_url,
            settings.internal_token, request.headers.get("X-AI-Ticket") or "")
    except TicketRejected as exc:
        return None, _reject_ticket(exc.reason, trace_id)
    except PortalUnreachable as exc:
        # 票通道断属服务侧不可用：⛔ 不伪装成 401「票过期」（那会让前端无限重换票）
        LOGGER.warning("trace_id=%s 工作流口：票通道不可用（%s）⇒ 503", trace_id, type(exc).__name__)
        return None, JSONResponse(status_code=503, headers={"X-Trace-Id": trace_id},
                                  content={"code": 50300, "message": "票通道不可用，请稍后重试",
                                           "data": None})
    return grant, None


def _workflow_error(trace_id: str, status: int, code: int, message: str) -> JSONResponse:
    """工作流口的错误信封：HTTP 状态码与 body code 同族（4xx/5xx 同值，承 WO-4 口径）。"""
    return JSONResponse(status_code=status,
                        content={"code": code, "message": message, "data": None},
                        headers={"X-Trace-Id": trace_id})


def _db_unavailable(trace_id: str, exc: WorkflowDbUnavailable) -> JSONResponse:
    return _workflow_error(trace_id, 503, WORKFLOW_DB_UNAVAILABLE_CODE,
                           f"工作流库不可用（{exc}）")


class WorkflowCreateBody(BaseModel):
    """`POST /ops/workflows` 请求体。

    ⛔ `extra="ignore"` + 无任何身份字段：actor 只从会话取，请求体自报 `actor`/`created_by`
    一律被丢弃（判据钉这一格）。
    `step_params` 在本口**只做形状校验、不落库**（两表无参数列，⛔ 本批零 DDL）——
    权威载体是 `POST /ops/workflows/{id}/tick` 的 body（一步开步时按注册表契约校验）。
    """

    model_config = ConfigDict(extra="ignore")
    incident_id: int
    order_id: int
    scenario: str = DEFAULT_WORKFLOW_SCENARIO
    step_params: dict[str, Any] | None = None


class WorkflowTickBody(BaseModel):
    """`POST /ops/workflows/{id}/tick` 请求体：`{"step_params": {"1": {"apply_id": 321}}}`。"""

    model_config = ConfigDict(extra="ignore")
    step_params: dict[str, Any] | None = None


@router.post("/ops/workflows", response_model=None)
async def ops_workflow_create(request: Request, body: WorkflowCreateBody) -> JSONResponse:
    """建一个工作流 run（六步全 PENDING）⇒ 202 + `Location: /ops/workflows/{id}`。"""
    trace_id = uuid4().hex
    grant, rejected = await _resolve_workflow_session(request, trace_id)
    if rejected is not None:
        return rejected
    from app import ops_workflow as wf
    if body.scenario not in wf.SCENARIO_STEPS:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE,
                               f"场景未登记：{body.scenario}（在册：{sorted(wf.SCENARIO_STEPS)}）")
    try:
        step_params = _parse_step_params_json(body.step_params)
    except ValueError as exc:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE, str(exc))
    try:
        run_id, run_no = _workflow_gateway(request).create(
            incident_id=body.incident_id, order_id=body.order_id, scenario=body.scenario)
    except WorkflowNotFound as exc:
        return _workflow_error(trace_id, 404, WORKFLOW_NOT_FOUND_CODE, str(exc))
    except WorkflowConflict as exc:
        return _workflow_error(trace_id, 409, WORKFLOW_CONFLICT_CODE, str(exc))
    except WorkflowDbUnavailable as exc:
        return _db_unavailable(trace_id, exc)
    LOGGER.info("trace_id=%s 工作流已建 run_id=%s run_no=%s scenario=%s incident=%s order=%s"
                " actor=%s step_param_keys=%s",
                trace_id, run_id, run_no, body.scenario, body.incident_id, body.order_id,
                grant.session_id, sorted(step_params))
    return JSONResponse(status_code=202,
                        headers={"X-Trace-Id": trace_id, "Location": f"/ops/workflows/{run_id}"},
                        content={"code": 200, "message": "accepted",
                                 "data": {"run_id": run_id, "run_no": run_no,
                                          "scenario": body.scenario,
                                          "total_steps": len(wf.SCENARIO_STEPS[body.scenario]),
                                          "actor": grant.session_id}})


@router.get("/ops/workflows", response_model=None)
async def ops_workflow_list(request: Request) -> JSONResponse:
    """列 run（只读；投影列见 `_DbWorkflowGateway._RUN_COLUMNS`，按 id 倒序）。"""
    trace_id = uuid4().hex
    grant, rejected = await _resolve_workflow_session(request, trace_id)
    if rejected is not None:
        return rejected
    try:
        runs = _workflow_gateway(request).list_runs()
    except WorkflowDbUnavailable as exc:
        return _db_unavailable(trace_id, exc)
    LOGGER.info("trace_id=%s 工作流列表 %d 行 actor=%s", trace_id, len(runs), grant.session_id)
    return JSONResponse(content={"code": 200, "message": "success", "data": {"runs": runs}},
                        headers={"X-Trace-Id": trace_id})


@router.get("/ops/workflows/{run_id}", response_model=None)
async def ops_workflow_detail(request: Request, run_id: int) -> JSONResponse:
    """详情：run 一行 + steps（按 step_no 升序；只读）。"""
    trace_id = uuid4().hex
    grant, rejected = await _resolve_workflow_session(request, trace_id)
    if rejected is not None:
        return rejected
    try:
        run, steps = _workflow_gateway(request).load(run_id)
    except WorkflowNotFound as exc:
        return _workflow_error(trace_id, 404, WORKFLOW_NOT_FOUND_CODE, str(exc))
    except WorkflowDbUnavailable as exc:
        return _db_unavailable(trace_id, exc)
    return JSONResponse(content={"code": 200, "message": "success",
                                 "data": {"run": run, "steps": steps}},
                        headers={"X-Trace-Id": trace_id})


@router.post("/ops/workflows/{run_id}/tick", response_model=None)
async def ops_workflow_tick(request: Request, run_id: int, body: WorkflowTickBody) -> JSONResponse:
    """推进一步（复用 `runner.tick`；⛔ 不新增任何执行语义——仍不调网关执行口、不跳审批）。"""
    trace_id = uuid4().hex
    grant, rejected = await _resolve_workflow_session(request, trace_id)
    if rejected is not None:
        return rejected
    try:
        step_params = _parse_step_params_json(body.step_params)
    except ValueError as exc:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE, str(exc))
    try:
        out = _workflow_gateway(request).tick(run_id, step_params)
    except WorkflowNotFound as exc:
        return _workflow_error(trace_id, 404, WORKFLOW_NOT_FOUND_CODE, str(exc))
    except WorkflowDbUnavailable as exc:
        return _db_unavailable(trace_id, exc)
    LOGGER.info("trace_id=%s tick run_id=%s kind=%s step=%s actor=%s detail=%s",
                trace_id, run_id, out.kind, out.step_no, grant.session_id, out.detail[:120])
    return JSONResponse(content={"code": 200, "message": "success",
                                 "data": {"run_id": run_id, "kind": out.kind,
                                          "step_no": out.step_no, "detail": out.detail,
                                          "actor": grant.session_id}},
                        headers={"X-Trace-Id": trace_id})
