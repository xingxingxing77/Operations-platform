# -*- coding: utf-8 -*-
"""mall-ai 侧的运维（MallOps）HTTP 入口，路由由 main.py 通过 include_router 挂载。

提供三组接口：

- `POST /ops/diagnose`：服务间触发诊断。要求内网令牌，缺失或错误一律 401
  （校验复用 `main._internal_token_matches`，与其他 internal 接口形制相同）。
  本端点只负责受理与派发：部署面可在 `app.state.ops_diagnose_dispatch` 注入派发函数
  （可同步可异步）；未注入时仅返回 202 受理，诊断改由 CLI
  `jobs/ops_diagnose.py --run-id N` 拉起。本模块不 import `jobs`。
- `GET /ops/diagnosis/{runId}/events`：SSE 实时事件流。访问凭据是一次性票
  （走 `resolve_ticket`，与 AI 对话票同一套）；票的一次性、60 秒有效期等规则由前端
  约束，本侧只校验票是否有效。事件从 `ops_diagnosis_event` 表读出后逐帧下发；
  `Last-Event-ID` 头的值就是游标 seq，断线或进程重启后从事件表重放
  （游标缺失、非法或早于最小 seq 时从 0 全量重放，靠 seq 去重）。
- 工作流四口：`POST /ops/workflows`（建 run，202 + `Location`）、
  `GET /ops/workflows`（列 run，只读）、`GET /ops/workflows/{id}`（详情 run + steps，只读）、
  `POST /ops/workflows/{id}/tick`（推进一步，转调 `ops_workflow_runner.tick`）。
  运营身份有两个可信来源：内网令牌（mall-admin 代理转发）或一次性票（`X-AI-Ticket`）；
  actor 只从这两处取，请求体自报的身份一律忽略，未登录返回 401。

关键约束：

- 事件先写入数据库、再由本端点读库重放推流。写事件的是 CLI 作业进程，与本服务不是
  同一个进程，因此 SSE 端点不订阅任何进程内缓冲。
- 每帧带 `id: {seq}`，浏览器按 SSE 规范在重连时自动回传 `Last-Event-ID`。
- tick 只是 `runner.tick` 的 HTTP 包装，不新增任何执行语义：仍是一步一个计划、
  每一步各自审批，从不调用网关的执行接口（实际执行由人按既有流程触发）。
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
from pydantic import BaseModel, ConfigDict, Field

from app.ops_events import EVENT_TYPES
from app.ticket import PortalUnreachable, TicketRejected, resolve_ticket

LOGGER = logging.getLogger("mall-ai.routes_ops")

router = APIRouter()

#: 收到即关闭推流的终态事件类型（补课线 04 §I.3）：四个 run_* 终态。
#: `diagnosis_completed` 只是分析阶段完成，⛔ 当终态（否则规划/起草还没跑完就关流）。
TERMINAL_EVENTS: frozenset[str] = frozenset({
    "run_completed", "run_failed", "run_insufficient_evidence", "run_cancelled"})

#: 读事件的 SQL：`event_class = 1` 只取普通诊断事件；
#: `event_class = 2` 是预算账务事件，不在 SSE 事件清单里，不下发。
#: `payload` 列存的已是脱敏后的 JSON；`create_time` 供重放帧还原事件原始发生时间。
_EVENT_SQL = ("SELECT run_id, seq, event_type, agent_id, task_id, payload, create_time"
              " FROM ops_diagnosis_event WHERE run_id = %s AND seq > %s AND event_class = 1"
              " ORDER BY seq ASC")

#: SSE 轮询的缺省间隔与次数上限；可由 `app.state.ops_sse_poll_interval` /
#: `ops_sse_max_polls` 覆盖（测试据此注入极小值，不依赖真实定时器）。
_DEFAULT_POLL_INTERVAL = 1.0
_DEFAULT_MAX_POLLS = 600   # 约 10 分钟上限（与诊断租约 600 秒对齐）；到顶后如实关流，不无限挂起连接


class DiagnoseBody(BaseModel):
    """`POST /ops/diagnose` 的请求体，形如 `{"run_id": 123}`。"""

    model_config = ConfigDict(extra="ignore")
    run_id: int


def _internal_token_ok(request: Request) -> bool:
    """校验内网令牌，fail-closed：期望值为空或请求缺头一律不通过。

    实现复用 `main._internal_token_matches`（懒 import 避免循环依赖），
    与既有 internal 接口逐字一致（`hmac.compare_digest` 比较）。
    """
    from app.main import _internal_token_matches
    return _internal_token_matches(request.headers.get("X-Mall-Internal-Token"),
                                   request.app.state.settings.internal_token)


def _unauthorized(trace_id: str) -> JSONResponse:
    """内部令牌校验失败时的 401 响应（业务码复用票据失效的码位）。"""
    from app.main import TICKET_EXPIRED_CODE
    return JSONResponse(
        status_code=401,
        content={"code": TICKET_EXPIRED_CODE, "message": "内部令牌不可用", "data": None},
        headers={"X-Trace-Id": trace_id},
    )


def _runbook_client(request: Request):
    """知识库只读客户端（进程内复用；ES 未配置时返回 None）。"""
    from app.retrieval.runbook import RunbookClient

    client = getattr(request.app.state, "runbook_client", None)
    if client is None:
        settings = request.app.state.settings
        if not getattr(settings, "es_base_url", None):
            return None
        client = RunbookClient(es_base_url=settings.es_base_url)
        request.app.state.runbook_client = client
    return client


def _envelope(trace_id: str, status: int, data: dict, message: str | None = None) -> JSONResponse:
    return JSONResponse(status_code=status, headers={"X-Trace-Id": trace_id},
                        content={"code": status, "message": message or ("OK" if status == 200 else
                                 (data or {}).get("reason", "ERROR")),
                                 "data": data})


@router.get("/ops/internal/runbook/search", response_model=None)
async def runbook_search(request: Request, q: str = "", page: int = 1, page_size: int = 20,
                         index_revision: str | None = None) -> JSONResponse:
    """L6-3 内部只读检索口（admin 代理专用；浏览器拿不到内部令牌）。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    client = _runbook_client(request)
    if client is None:
        return _envelope(trace_id, 503, {"reason": "search-unavailable", "message": "ES 未配置"})
    result = await client.search(q, page=page, page_size=page_size,
                                 index_revision=index_revision)
    return _envelope(trace_id, result.status, result.data)


@router.get("/ops/internal/runbook/chunks/{chunk_id}", response_model=None)
async def runbook_chunk(request: Request, chunk_id: str, version: str | None = None,
                        index_revision: str | None = None) -> JSONResponse:
    """L6-3 内部只读详情口；撤稿/过期/版本变化分别回 410/410/409。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    client = _runbook_client(request)
    if client is None:
        return _envelope(trace_id, 503, {"reason": "search-unavailable", "message": "ES 未配置"})
    result = await client.detail(chunk_id, version=version, index_revision=index_revision)
    data = result.data if isinstance(result.data, dict) else {}
    return _envelope(trace_id, result.status, data)


@router.get("/ops/scenarios", response_model=None)
async def ops_scenario_registry(request: Request) -> JSONResponse:
    """L3 场景注册表（只读）：类型 → 场景 → 必派域/假设/证据/禁动作。

    AG-P2 起真源为 `document/ops/registry/`（当前进程加载结果 `app.state.ops_registry`）；
    `registry_version + registry_digest` 供 run 绑版与对账；`registry_source` 标 primary/baseline/none。
    无注册表降级态（source=none）返回 503 `OPS_REGISTRY_UNAVAILABLE`（不伪造选项）。
    ⛔ 不接受查询参数覆盖注册表（那等于让调用方改写"什么算必派域"）。
    """
    import dataclasses

    from app import ops_scenarios
    from app.ops_registry import current_registry

    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    loaded = getattr(request.app.state, "ops_registry", None)
    if loaded is None:
        loaded = current_registry()
    if loaded is None or loaded.registry is None:
        return JSONResponse(
            status_code=503, headers={"X-Trace-Id": trace_id},
            content={"code": 50301, "message": "OPS_REGISTRY_UNAVAILABLE: 注册表不可用",
                     "data": {"reason": "OPS_REGISTRY_UNAVAILABLE",
                              "registry_source": "none",
                              "registry_degraded": True,
                              "registry_degraded_reason": (loaded.degraded_reason
                                                          if loaded is not None else None)}})
    # 场景列表按「本次加载结果 loaded.registry」现算（与上面 meta 同源，不依赖模块级冻结常量）
    registry = loaded.registry
    hyp_by_id = {h.hypothesis_id: h for h in registry.hypotheses}
    scenarios = []
    for row in registry.scenarios:
        spec = ops_scenarios._to_legacy_scenario(row)
        doc = dataclasses.asdict(spec)
        doc["name"] = row.title
        doc["hypotheses"] = [dataclasses.asdict(ops_scenarios._to_legacy_hypothesis(hyp_by_id[h]))
                             for h in row.hypothesis_ids if h in hyp_by_id]
        scenarios.append(doc)
    summary = dict(ops_scenarios.registry_summary())
    summary["digest"] = registry.digest()
    summary["registry_digest"] = registry.digest()
    summary["registry_version"] = registry.registry_version
    taxonomy_nodes = [
        {"id": node.id, "name": node.name, "default_scenarios": list(node.default_scenarios),
         "aliases_event_types": list(node.aliases_event_types)}
        for node in loaded.registry.taxonomy_nodes
    ]
    evidence_kinds = [
        {"id": kind.id, "name": kind.name, "family": kind.family}
        for kind in loaded.registry.evidence_kinds
    ]
    return JSONResponse(status_code=200, headers={"X-Trace-Id": trace_id},
                        content={"code": 200, "message": "OK", "data": {
                            **summary,
                            "scenarios": scenarios,
                            "taxonomy_nodes": taxonomy_nodes,
                            "evidence_kinds": evidence_kinds,
                            "registry_source": loaded.source,
                            "registry_degraded": loaded.degraded,
                            "registry_degraded_reason": loaded.degraded_reason,
                            "legacy_type_aliases": dict(ops_scenarios.LEGACY_TYPE_ALIASES),
                            "unknown_evidence_requirements": [
                                dataclasses.asdict(e) for e in ops_scenarios.UNKNOWN_EVIDENCE_REQUIREMENTS],
                        }})


@router.get("/ops/stages", response_model=None)
async def ops_stage_registry(request: Request) -> JSONResponse:
    """业务阶段注册表（L1b）：只读元数据，供诊断/读面确认阶段编码与必需证据。

    阶段定义是判定口径，真源在 `app/ops_stages.py`；本口只做只读回显，
    ⛔ 不接收任何来自请求体的阶段覆盖（否则调用方就能改写"什么算缺证"）。
    """
    from app import ops_stages

    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    stages = [{
        "stage_code": spec.stage_code,
        "version": spec.version,
        "flow_kind": spec.flow_kind,
        "object_type": spec.object_type,
        "predecessors": list(spec.predecessors),
        "fact_sources": list(spec.fact_sources),
        "required_evidence": list(spec.required_evidence),
        "timeout_rule": spec.timeout_rule,
        "terminal_semantics": spec.terminal_semantics,
    } for spec in ops_stages.STAGE_REGISTRY]
    return JSONResponse(status_code=200, headers={"X-Trace-Id": trace_id},
                        content={"code": 200, "message": "OK", "data": {
                            "registry_version": ops_stages.STAGE_REGISTRY_VERSION,
                            "stages": stages}})


@router.post("/ops/diagnose", response_model=None)
async def ops_diagnose(request: Request, body: DiagnoseBody) -> JSONResponse:
    """服务间触发口：受理指定 run 的诊断。内网令牌 fail-closed，缺失或错误一律 401。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        LOGGER.warning("trace_id=%s /ops/diagnose 内部令牌被拒", trace_id)
        return _unauthorized(trace_id)

    dispatch = getattr(request.app.state, "ops_diagnose_dispatch", None)
    if dispatch is None:
        # 未注入派发函数：只返回受理，诊断由 CLI `jobs/ops_diagnose.py --run-id N` 另行拉起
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
    """默认事件源：用只读账号按 seq 升序读 `ops_diagnosis_event` 表。

    数据库连接参数或口令缺失时直接抛 `DbError`（fail-loud），不静默降级。
    """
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
    """选择事件源：`app.state.ops_events_source` 有注入时优先使用（测试替身），否则走默认实现。"""
    source = getattr(request.app.state, "ops_events_source", None)
    return source if source is not None else _default_event_source(request)


def _decode_payload(row: dict) -> dict[str, Any]:
    """把事件行的 payload（bytes/str/dict 均可能出现）统一解码成 dict；无法解析时按空 dict 处理。"""
    payload = row.get("payload")
    if isinstance(payload, (bytes, bytearray)):
        payload = payload.decode("utf-8")
    if isinstance(payload, str):
        payload = json.loads(payload) if payload else {}
    return dict(payload) if isinstance(payload, dict) else {}


def _frame(row: dict, now_iso: str) -> str:
    """把一行数据库事件转成一帧 SSE 文本：`id:{seq}` + `event:{type}` + `data:{json}` + 空行。"""
    data = _decode_payload(row)
    data.setdefault("runId", int(row["run_id"]))
    data["seq"] = int(row["seq"])
    if row.get("agent_id") and "agentId" not in data:
        data["agentId"] = row["agent_id"]
    if row.get("task_id") and "taskId" not in data:
        data["taskId"] = row["task_id"]
    # 重放帧的 ts 取事件行的 create_time（原始发生时间，本地时间 ISO 字符串）；
    # 缺 create_time 时才回退到读取时刻。data.setdefault 语义保持不变：
    # 实时帧若已在 payload 里带写入时 ts，这里不会覆盖它。
    created = row.get("create_time")
    if isinstance(created, dt.datetime):
        created_ts = created.isoformat()
    elif created:
        created_ts = str(created)
    else:
        created_ts = now_iso
    data.setdefault("ts", created_ts)
    event_type = str(row["event_type"])
    if event_type not in EVENT_TYPES:
        # 事件类型清单之外的类型如实照发（丢帧会掩盖写入方的越界写入），并留一行警示。
        LOGGER.warning("诊断事件类型不在 §C1 词表：%s（run_id=%s seq=%s）",
                       event_type, row.get("run_id"), row.get("seq"))
    body = json.dumps(data, ensure_ascii=False, default=str)
    return f"id: {int(row['seq'])}\nevent: {event_type}\ndata: {body}\n\n"


@router.get("/ops/diagnosis/{run_id}/events", response_model=None)
async def ops_diagnosis_events(request: Request, run_id: int):
    """SSE 实时事件流：校验票据后从事件表按 seq 重放，支持 `Last-Event-ID` 续传。"""
    from app.main import _reject_ticket, _request_id, _stream_headers

    trace_id = uuid4().hex
    state = request.app.state
    settings = state.settings

    ticket = request.query_params.get("ticket") or ""
    try:
        await resolve_ticket(settings.ticket_secret, state.http, settings.portal_base_url,
                             settings.internal_token, ticket)
    except TicketRejected as exc:
        # 本通道的 401 只有一个含义：票需要重新获取（与 /chat/stream 的处理一致）
        return _reject_ticket(exc.reason, trace_id)
    except PortalUnreachable as exc:
        # 校验票据要回调 portal 服务，它不可用属服务端故障：本通道必须先验票才能读库，
        # 没有可降级的内容。不伪装成 401「票过期」（那会让前端无限重换票），
        # 返回 503 让前端稍后重试。
        LOGGER.warning("trace_id=%s 诊断流：票通道不可用（%s）⇒ 503", trace_id, type(exc).__name__)
        return JSONResponse(status_code=503, headers={"X-Trace-Id": trace_id},
                            content={"code": 50300, "message": "票通道不可用，请稍后重试", "data": None})

    try:
        since = int(request.headers.get("Last-Event-ID") or 0)
    except ValueError:
        since = 0   # 游标非法时退回 0 全量重放（靠 seq 去重），不因一个请求头中断整个流

    source = _event_source(request)
    interval = float(getattr(state, "ops_sse_poll_interval", _DEFAULT_POLL_INTERVAL))
    max_polls = int(getattr(state, "ops_sse_max_polls", _DEFAULT_MAX_POLLS))
    headers = _stream_headers(_request_id(request), trace_id)

    async def stream():
        cursor = since
        polls = 0
        while polls < max_polls:
            # fetch 是同步 pymysql 读（默认实现每轮新建连接）：必须卸载到工作线程，
            # ⛔ 直接在事件循环线程上执行——轮询期间整个进程的所有并发连接都被卡住。
            rows = await asyncio.to_thread(source, run_id, cursor)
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
                yield ": keep-alive\n\n"   # SSE 注释帧，仅用于保活，不触发前端事件
            polls += 1
            if interval > 0:
                await asyncio.sleep(interval)

    return StreamingResponse(stream(), media_type="text/event-stream", headers=headers)


# ---------------------------------------------------------------------------
# 跨域工作流四口
#
# 数据面是 ops_workflow_run / ops_workflow_step 两张表；状态机、落库层、
# 编排循环已在 ops_workflow / ops_workflow_store / ops_workflow_runner 实现完毕，
# 本段只做 HTTP 接线：
#   POST   /ops/workflows            建 run（202 + Location）
#   GET    /ops/workflows            列 run（只读）
#   GET    /ops/workflows/{id}       详情 run + steps（只读）
#   POST   /ops/workflows/{id}/tick  推进一步（转调 runner.tick）
# 三条约束（HTTP 层不得破坏）：
#   ① actor 只从会话取（内网令牌或一次性票），请求体自报身份一律忽略；
#   ② tick 不新增执行语义——不调网关执行接口、不跳过审批、一步一个计划；
#   ③ 未启用的动作 fail-closed（ACTION_DISABLED 时该步停住等人处理，
#      编排层不代为发起计划）。
# ---------------------------------------------------------------------------

#: 工作流接口自有的业务码（与主链接口的 40101/40000/42901 及 SSE 的 50300 互不冲突）
WORKFLOW_BAD_REQUEST_CODE = 40001       # 场景未登记 / step_params 形状错
WORKFLOW_NOT_FOUND_CODE = 40400         # incident 不存在 / run 不存在
WORKFLOW_CONFLICT_CODE = 40900          # 同一 incident 已有进行中的 run
WORKFLOW_DB_UNAVAILABLE_CODE = 50301    # 数据库连不上 / 连接凭据缺失（响应消息不带 DSN 与口令）

#: 目前唯一登记场景的缺省值；步骤清单的权威来源是 `ops_workflow.SCENARIO_STEPS`，此处不另建一份
DEFAULT_WORKFLOW_SCENARIO = "cancel_paid_partially_shipped_order"


class WorkflowNotFound(Exception):
    """工作流接口 404 的来源：incident 不存在或 run 不存在。"""

    def __init__(self, what: str):
        super().__init__(what)
        self.what = what


class WorkflowConflict(Exception):
    """工作流接口 409 的来源：同一 incident 已有进行中的 run。

    唯一性靠建 run 前查询兜底保证，数据库层没有对应的唯一索引。
    """


class WorkflowDbUnavailable(Exception):
    """工作流接口 503 的来源：数据库连接参数缺失、连不上或 pymysql 报错。"""


def _db_failure_types() -> tuple[type[BaseException], ...]:
    """归类为"数据库不可用"（503）的异常类型：配置缺失（DbError）+ pymysql 全部错误。"""
    import pymysql.err
    from app import db_ops
    return (db_ops.DbError, pymysql.err.MySQLError)


def _parse_step_params_json(raw: dict[str, Any] | None) -> dict[int, dict[str, Any]]:
    """把 JSON 形态的 `步号: {参数名: 值}` 转成 `{int: dict}`，如 `{"1": {"apply_id": 321}}`。

    规则与 CLI 的 `_parse_step_params`（jobs/ops_workflow.py）一致：键必须是正整数步号，
    值必须是非空对象；不做类型猜测、不补默认值。形状错误抛 `ValueError`，
    由路由层翻译成 400，不会当成 500。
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
    """工作流 HTTP 口与数据库之间的接缝；测试可向 `app.state.ops_workflow_gateway`
    注入替身，整体替换本类。

    连接配置走 `db_ops.DbConfig.from_env`（口令缺失时 fail-loud）；读用 ops_reader
    账号、写用 ops_writer 账号，与运维面既有的读写账号分工一致。本类不 import `jobs`：
    CLI 与 HTTP 是两个独立入口，两者都不调用网关的执行接口。

    下面的查询列是本接口自有的展示投影（不是编排层用的 RunView/StepView 视图，
    那是 `store.load` 供 next_move 使用的）；运营侧需要看到结果码、错误和时间。
    """

    #: run 的读投影列；recovery_owner/lease/fence 等恢复字段供恢复扫描器使用，不对外暴露
    _RUN_COLUMNS = ("id", "run_no", "incident_id", "order_id", "scenario", "status",
                    "current_step", "total_steps", "outcome_code", "create_time", "finished_at")
    #: step 的读投影列；回显幂等键，便于重放与对账时溯源
    _STEP_COLUMNS = ("step_no", "action_id", "status", "plan_id", "execution_id",
                     "idempotency_key", "outcome_code", "error_code", "error_msg",
                     "verify_result", "started_at", "finished_at")

    def __init__(self, cfg):
        self._cfg = cfg

    @staticmethod
    def _jsonable(row: dict) -> dict:
        """把投影行转成 JSON 安全形态：DATETIME 转成 ISO 字符串。

        必须做这一步：`JSONResponse` 序列化裸 datetime 会直接 500
        （SSE 帧走的是手写 `json.dumps(default=str)`，才没暴露这个问题）。
        """
        return {k: (v.isoformat() if isinstance(v, dt.datetime) else v) for k, v in row.items()}

    # -- 创建：先校验 incident 存在、再持创建闸锁复查活动 run，然后 store.create_run ----------------
    #: 建 run 创建闸锁的等待上限（秒）：等并发创建者收尾；拿到锁后再查一次活动 run
    _CREATE_LOCK_TIMEOUT = 5

    def create(self, *, incident_id: int, order_id: int, scenario: str) -> tuple[int, str]:
        from app import db_ops, ops_workflow as wf, ops_workflow_store as store
        lock_name = f"ops_workflow_run_create:{incident_id}"
        try:
            reader = db_ops.open_reader(self._cfg)
            try:
                with reader.cursor() as cur:
                    cur.execute("SELECT id FROM ops_incident WHERE id = %s", (incident_id,))
                    if cur.fetchone() is None:
                        raise WorkflowNotFound(f"incident {incident_id} 不存在")
                # 同一 incident 同时只允许一个进行中的 run。此前靠「先查后插」兜底（03 §3.11），
                # 但查与插跨两条连接且中间无互斥：并发创建者都看到"无活动 run" ⇒ 双插入（TOCTOU）。
                # 现在用跨连接咨询锁把「查 + 插」对竞争者变成原子段：GET_LOCK 不需要额外授权、
                # 连接断开自动释放（无死锁残留）。拿不到锁 = 有并发创建在途 ⇒ 按冲突处理，客户端重试。
                with reader.cursor() as cur:
                    cur.execute("SELECT GET_LOCK(%s, %s) AS got", (lock_name, self._CREATE_LOCK_TIMEOUT))
                    row = cur.fetchone()
                got = row.get("got") if isinstance(row, dict) else None
                if got != 1:
                    raise WorkflowConflict(
                        f"incident {incident_id} 创建闸被并发请求持有"
                        f"（等待 {self._CREATE_LOCK_TIMEOUT}s 未获锁），请重试")
                try:
                    with reader.cursor() as cur:
                        # 活动 run 检查必须在持锁后再做：等待期里上一个创建者可能刚好建成
                        cur.execute("SELECT id FROM ops_workflow_run"
                                    " WHERE incident_id = %s AND status IN (%s, %s) ORDER BY id LIMIT 1",
                                    (incident_id, wf.RUN_RUNNING, wf.RUN_STEP_VERIFYING))
                        if cur.fetchone() is not None:
                            raise WorkflowConflict(
                                f"incident {incident_id} 已有活动 run（一 incident 一活动 run，03 §3.11）")
                    writer = db_ops.open_writer(self._cfg)
                    try:
                        return store.create_run(writer, incident_id=incident_id,
                                                order_id=order_id, scenario=scenario)
                    finally:
                        writer.close()
                finally:
                    with reader.cursor() as cur:
                        cur.execute("SELECT RELEASE_LOCK(%s) AS released", (lock_name,))
                        cur.fetchone()
            finally:
                reader.close()
        except (WorkflowNotFound, WorkflowConflict):
            raise
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(f"{type(exc).__name__}") from exc

    # -- 查询：列出 run / run 详情（run + steps）-------------------------------------------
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

    # -- 推进一步：转调 runner.tick（不新增执行语义）----------------------------------------
    def tick(self, run_id: int, step_params: dict[int, dict[str, Any]]):
        from app import db_ops, ops_workflow_runner as runner, ops_workflow_store as store
        try:
            conn = db_ops.open_writer(self._cfg)
            try:
                return runner.tick(conn, run_id, step_params)
            finally:
                conn.close()
        except store.StoreError as exc:
            # store 的"行不存在"是本接口唯一的 404 来源；其余 StoreError
            # （如列白名单不合法）属服务端缺陷，原样上抛为 500，不伪装成 404
            if str(exc).startswith("run 不存在"):
                raise WorkflowNotFound(str(exc)) from exc
            raise
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(f"{type(exc).__name__}") from exc

    # -- 人工签字跳过非可执行步骤（T3 第 3/6 步 L3 禁用的人工绕行） ---------------------------
    def skip(self, run_id: int, step_no: int, *, actor: str, reason: str,
             idempotency_key: str) -> dict[str, Any]:
        """只允许跳过未启用/只读动作的 PENDING 步骤；enabled 可执行动作必须走审批。

        跳过不改 run 终态；下一次 tick 把 SKIPPED 视为已结算继续推进。审计写失败
        不回滚人工签字（步骤行是主事实），响应里用 audit_written 如实回显。
        """
        from app import db_ops, ops_workflow as wf, ops_workflow_store as store
        conn = None
        try:
            conn = db_ops.open_writer(self._cfg)
            try:
                run, steps = store.load(conn, run_id)
            except store.StoreError as exc:
                if str(exc).startswith("run 不存在"):
                    raise WorkflowNotFound(str(exc)) from exc
                raise
            if run.status != wf.RUN_RUNNING:
                raise WorkflowConflict(f"run {run_id} 当前状态 {run.status} 不允许人工跳过")
            step = next((s for s in steps if s.step_no == step_no), None)
            if step is None:
                raise WorkflowNotFound(f"run {run_id} 没有第 {step_no} 步")
            if step.status == wf.STEP_SKIPPED:
                return {"run_id": run_id, "run_no": run.run_no, "step_no": step_no,
                        "action_id": step.action_id, "status": wf.STEP_SKIPPED,
                        "outcome_code": "SKIPPED", "actor": actor, "reason": reason,
                        "already_skipped": True, "audit_written": False}
            if step.status != wf.STEP_PENDING:
                raise WorkflowConflict(
                    f"第 {step_no} 步当前状态 {step.status} 不可跳过（只接受 PENDING）")
            if not wf.step_is_skippable(step.action_id):
                raise WorkflowConflict(
                    f"第 {step_no} 步动作 {step.action_id} 是可执行动作，⛔ 不允许跳过；请走审批/执行")
            ok = store.advance_step(
                conn, run_id=run_id, step_no=step_no,
                from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED,
                outcome_code="SKIPPED", error_code="L3_SKIPPED",
                error_msg=f"SKIPPED_BY {actor}: {reason}"[:500],
                finished_at=dt.datetime.now())
            if not ok:
                latest = store.load(conn, run_id)[1]
                now = next((s for s in latest if s.step_no == step_no), None)
                if now is not None and now.status == wf.STEP_SKIPPED:
                    return {"run_id": run_id, "run_no": run.run_no, "step_no": step_no,
                            "action_id": step.action_id, "status": wf.STEP_SKIPPED,
                            "outcome_code": "SKIPPED", "actor": actor, "reason": reason,
                            "already_skipped": True, "audit_written": False}
                raise WorkflowConflict(f"第 {step_no} 步并发状态已变，跳过未生效")
            audit_written = False
            try:
                with conn.cursor() as cur:
                    cur.execute(
                        "INSERT INTO ops_audit_event"
                        " (incident_id, actor, action, before_state, after_state, detail, event_key)"
                        " VALUES (%s, %s, %s, %s, %s, CAST(%s AS JSON), %s)",
                        (run.incident_id, actor, "SKIP_STEP", "1", "7",
                         json.dumps({"run_id": run_id, "run_no": run.run_no,
                                     "step_no": step_no, "action_id": step.action_id,
                                     "reason": reason, "idempotency_key": idempotency_key,
                                     "source": "workflow-skip"}, ensure_ascii=False, default=str),
                         f"workflow:{run_id}:step:{step_no}:skip:{actor}"))
                audit_written = True
            except _db_failure_types() as exc:
                LOGGER.warning("workflow skip audit failed: run=%s step=%s %s",
                               run_id, step_no, type(exc).__name__)
            return {"run_id": run_id, "run_no": run.run_no, "step_no": step_no,
                    "action_id": step.action_id, "status": wf.STEP_SKIPPED,
                    "outcome_code": "SKIPPED", "actor": actor, "reason": reason,
                    "already_skipped": False, "audit_written": audit_written}
        except (WorkflowNotFound, WorkflowConflict):
            raise
        except _db_failure_types() as exc:
            raise WorkflowDbUnavailable(type(exc).__name__) from exc
        finally:
            if conn is not None:
                conn.close()


def _workflow_gateway(request: Request):
    """取工作流接缝对象：`app.state.ops_workflow_gateway` 有注入时优先使用（测试替身），
    否则按数据库连接配置装配默认实现（口令缺失时 fail-loud）。
    """
    gate = getattr(request.app.state, "ops_workflow_gateway", None)
    if gate is not None:
        return gate
    from app import db_ops
    settings = request.app.state.settings
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    return _DbWorkflowGateway(cfg)


async def _resolve_workflow_session(request: Request, trace_id: str):
    """解析工作流接口的调用方身份，凭据有两种（二选一）：

    ① 内网令牌 `X-Mall-Internal-Token`：mall-admin 的工作流代理接口转发时携带；
    ② 一次性票 `X-AI-Ticket`：mall-ai 侧唯一的直接登录态。

    成功返回 `(grant, None)`；凭据被拒返回 `(None, 401 响应)`；
    票校验通道不可用返回 `(None, 503 响应)`。

    两种来源都能给出可信的 actor：令牌轨取 `X-Mall-Actor` 头，且仅在内网令牌校验通过
    时才采信（令牌缺失时该头根本不读，请求方伪造头或请求体的自报身份一律无效）；
    票轨取票的 sessionId。

    注意：鉴权在处理器内部执行（与 `/ops/diagnose` 相同），所以未登录 + 合法请求体
    返回 401，未登录 + 畸形请求体返回 422（Pydantic 校验先执行）。本组接口是内网
    接口，端点的存在本身不算秘密，按此形态即可。
    """
    from app.main import _internal_token_matches, _reject_ticket
    from app.ticket import Grant, PortalUnreachable, TicketRejected, resolve_ticket

    got_token = request.headers.get("X-Mall-Internal-Token")
    if got_token:
        # 令牌轨：令牌存在就必须匹配（fail-closed），令牌错误不许退回票通道绕行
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
        # 票校验通道不可用属服务端故障：不伪装成 401「票过期」（那会让前端无限重换票）
        LOGGER.warning("trace_id=%s 工作流口：票通道不可用（%s）⇒ 503", trace_id, type(exc).__name__)
        return None, JSONResponse(status_code=503, headers={"X-Trace-Id": trace_id},
                                  content={"code": 50300, "message": "票通道不可用，请稍后重试",
                                           "data": None})
    return grant, None


def _workflow_error(trace_id: str, status: int, code: int, message: str) -> JSONResponse:
    """工作流接口的错误响应：HTTP 状态码与响应体 code 同族（如 404 对应 40400）。"""
    return JSONResponse(status_code=status,
                        content={"code": code, "message": message, "data": None},
                        headers={"X-Trace-Id": trace_id})


def _db_unavailable(trace_id: str, exc: WorkflowDbUnavailable) -> JSONResponse:
    """数据库不可用时统一的 503 响应（消息只带异常类型名，不含连接串与口令）。"""
    return _workflow_error(trace_id, 503, WORKFLOW_DB_UNAVAILABLE_CODE,
                           f"工作流库不可用（{exc}）")


class WorkflowCreateBody(BaseModel):
    """`POST /ops/workflows` 的请求体。

    不接收任何身份字段：`extra="ignore"` 保证请求体里自报的 actor/created_by 被直接
    丢弃，操作者身份只从会话凭据解析。
    `step_params` 在本接口只做形状校验、不落库（run/step 两张表没有参数列）；
    参数的正式载体是 `POST /ops/workflows/{id}/tick` 的请求体，每步开始时
    按动作注册表的契约校验。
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


class WorkflowSkipBody(BaseModel):
    """`POST /ops/workflows/{id}/steps/{step_no}/skip` 请求体；身份只从内网令牌轨取。"""

    model_config = ConfigDict(extra="ignore")
    reason: str


class ManualPlanBody(BaseModel):
    """`POST /ops/repair-plans/draft` 请求体（P1-1 人工建计划）。

    身份字段（actor/created_by）不在模型里；`extra="ignore"` 让请求体自报的身份直接丢弃，
    actor 只从内网令牌轨的 `X-Mall-Actor` 头取。incident_no 由 admin 代理从路径带入。
    """

    model_config = ConfigDict(extra="ignore")
    incident_no: str
    action: str
    params: dict[str, Any] = Field(default_factory=dict)
    reason: str


@router.post("/ops/workflows", response_model=None)
async def ops_workflow_create(request: Request, body: WorkflowCreateBody) -> JSONResponse:
    """创建一个工作流 run（各步骤初始为 PENDING），返回 202 + `Location: /ops/workflows/{id}`。"""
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
    """列出所有 run（只读；返回列见 `_DbWorkflowGateway._RUN_COLUMNS`，按 id 倒序）。"""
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
    """run 详情：run 一行 + 全部 steps（按 step_no 升序，只读）。"""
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
    """推进工作流一步：转调 `runner.tick`，不新增执行语义（不调网关执行接口、不跳过审批）。"""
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


@router.post("/ops/workflows/{run_id}/steps/{step_no}/skip", response_model=None)
async def ops_workflow_skip(request: Request, run_id: int, step_no: int,
                            body: WorkflowSkipBody) -> JSONResponse:
    """人工签字跳过一条非可执行（未启用/只读）的 PENDING 步骤。

    ⛔ 只认内网令牌轨（admin 代理），actor 必须是 admin:<loginId>；请求体自报身份被丢弃。
    enabled 可执行动作必须走审批/执行，⛔ 不允许用跳过绕开。
    """
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    actor = (request.headers.get("X-Mall-Actor") or "").strip()
    if not actor.startswith("admin:"):
        return _workflow_error(trace_id, 403, 40300,
                               "人工跳过必须由 admin 会话发起（actor 需 admin:<loginId>）")
    idempotency_key = (request.headers.get("Idempotency-Key") or "").strip()
    if not idempotency_key:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE,
                               "Idempotency-Key 必填")
    if len(idempotency_key) > 96:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE,
                               "Idempotency-Key 超过 96 字符")
    reason = body.reason.strip()
    if not reason:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE, "reason 必填")
    if len(reason) > 500:
        return _workflow_error(trace_id, 400, WORKFLOW_BAD_REQUEST_CODE,
                               "reason 超过 500 字符")
    try:
        data = _workflow_gateway(request).skip(
            run_id, step_no, actor=actor, reason=reason,
            idempotency_key=idempotency_key)
    except WorkflowNotFound as exc:
        return _workflow_error(trace_id, 404, WORKFLOW_NOT_FOUND_CODE, str(exc))
    except WorkflowConflict as exc:
        return _workflow_error(trace_id, 409, WORKFLOW_CONFLICT_CODE, str(exc))
    except WorkflowDbUnavailable as exc:
        return _db_unavailable(trace_id, exc)
    LOGGER.info("trace_id=%s 工作流人工跳过 run=%s step=%s actor=%s already=%s audit=%s",
                trace_id, run_id, step_no, actor, data.get("already_skipped"),
                data.get("audit_written"))
    return JSONResponse(content={"code": 200, "message": "success", "data": data},
                        headers={"X-Trace-Id": trace_id})


# ---------------------------------------------------------------------------
# P1-1 人工建计划起草口：admin 代理 → 本口 → ops_writer 唯一写入
# ---------------------------------------------------------------------------

class _DbManualPlanGateway:
    """人工起草的数据库接缝：reader 查事件、writer 起草+审计，两连接用完即关。"""

    def __init__(self, cfg) -> None:
        self._cfg = cfg

    def draft(self, *, incident_no: str, action: str, params: dict[str, Any],
              reason: str, actor: str, idempotency_key: str) -> dict[str, Any]:
        from app import db_ops, ops_manual_plan
        reader = writer = None
        try:
            reader = db_ops.open_reader(self._cfg)
            writer = db_ops.open_writer(self._cfg)
            return ops_manual_plan.draft_manual_plan(
                reader, writer, incident_no=incident_no, action=action, params=params,
                reason=reason, actor=actor, idempotency_key=idempotency_key)
        except (ops_manual_plan.ManualPlanError, ops_manual_plan.ManualPlanDbUnavailable):
            raise
        except _db_failure_types() as exc:
            from app import ops_manual_plan
            raise ops_manual_plan.ManualPlanDbUnavailable(type(exc).__name__) from exc
        finally:
            if reader is not None:
                reader.close()
            if writer is not None:
                writer.close()


def _manual_plan_gateway(request: Request):
    """测试可注入 `app.state.ops_manual_plan_gateway`；生产按 ops 库配置装配。"""
    gate = getattr(request.app.state, "ops_manual_plan_gateway", None)
    if gate is not None:
        return gate
    from app import db_ops
    settings = request.app.state.settings
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    return _DbManualPlanGateway(cfg)


@router.post("/ops/repair-plans/draft", response_model=None)
async def ops_manual_plan_draft(request: Request, body: ManualPlanBody) -> JSONResponse:
    """人工起草一条 PLAN_READY 计划（只起草案，不审批/不执行）。

    ⛔ 只认内网令牌轨：本口由 admin 代理调用，浏览器不直连；actor 只取
    令牌校验通过后的 `X-Mall-Actor` 头。请求体自报的身份被 Pydantic 丢弃。
    """
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    actor = request.headers.get("X-Mall-Actor") or "svc:admin-proxy"
    idempotency_key = request.headers.get("Idempotency-Key") or ""
    if not idempotency_key.strip():
        return _workflow_error(trace_id, 400, 40000, "Idempotency-Key 必填")
    from app import ops_manual_plan
    try:
        data = _manual_plan_gateway(request).draft(
            incident_no=body.incident_no, action=body.action, params=body.params,
            reason=body.reason, actor=actor, idempotency_key=idempotency_key)
    except ops_manual_plan.ManualPlanError as exc:
        LOGGER.info("trace_id=%s 人工建计划被拒：%s incident=%s action=%s actor=%s",
                    trace_id, exc.code, body.incident_no, body.action, actor)
        return _workflow_error(trace_id, exc.status, exc.status * 100, exc.message)
    except ops_manual_plan.ManualPlanDbUnavailable as exc:
        LOGGER.warning("trace_id=%s 人工建计划库不可用：%s", trace_id, exc)
        return _workflow_error(trace_id, 503, 50300, f"起草库不可用（{exc}）")
    except Exception as exc:  # noqa: BLE001 —— 不把异常原文回给调用方
        LOGGER.exception("trace_id=%s 人工建计划内部错误", trace_id)
        return _workflow_error(trace_id, 500, 50000, f"内部错误（{type(exc).__name__}）")
    LOGGER.info("trace_id=%s 人工建计划 plan_id=%s incident=%s action=%s actor=%s replayed=%s",
                trace_id, data.get("plan_id"), body.incident_no, body.action, actor,
                data.get("replayed"))
    return JSONResponse(content={"code": 200, "message": "success", "data": data},
                        headers={"X-Trace-Id": trace_id})


# ---------------------------------------------------------------------------
# X-P2 只读运维助手：选项回读 + 只读问答（admin 内部代理，浏览器不直连）
# ---------------------------------------------------------------------------

def _assistant_error(trace_id: str, status: int, code: str, message: str | None = None,
                     *, agent: str | None = None, model: str | None = None,
                     degraded: bool = False) -> JSONResponse:
    data = None
    if degraded:
        data = {"reply": None, "suggested_steps": [], "agent": agent, "model": model,
                "degraded": True, "error_code": code}
    return JSONResponse(
        status_code=status,
        headers={"X-Trace-Id": trace_id},
        content={"code": status, "message": message or code, "data": data},
    )


@router.get("/ops/assistant/options", response_model=None)
async def ops_assistant_options(request: Request) -> JSONResponse:
    """返回配置驱动的 Agent/模型选项；缺模型配置时明确 available=false 与原因。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    from app import ops_assistant
    data = ops_assistant.options(request.app.state.settings)
    return JSONResponse(content={"code": 200, "message": "success", "data": data},
                        headers={"X-Trace-Id": trace_id})


@router.post("/ops/assistant/chat", response_model=None)
async def ops_assistant_chat(request: Request) -> JSONResponse:
    """只读运维助手问答；不写库、不保存提示词/回复原文，不可用回固定降级体。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    from app import ops_assistant

    try:
        payload = await request.json()
    except Exception:  # noqa: BLE001 —— 非法 JSON 统一按参数错
        return _assistant_error(trace_id, 400, "ASSISTANT_MESSAGE_INVALID",
                                "ASSISTANT_MESSAGE_INVALID: 请求体必须是 JSON 对象")
    if not isinstance(payload, dict):
        return _assistant_error(trace_id, 400, "ASSISTANT_MESSAGE_INVALID",
                                "ASSISTANT_MESSAGE_INVALID: 请求体必须是 JSON 对象")
    message = payload.get("message")
    if not isinstance(message, str) or not message.strip() or len(message) > 2000:
        return _assistant_error(trace_id, 400, "ASSISTANT_MESSAGE_INVALID",
                                "ASSISTANT_MESSAGE_INVALID: message 必须是 1~2000 字符")
    context = payload.get("context")
    if context is None:
        context = {}
    if not isinstance(context, dict):
        return _assistant_error(trace_id, 400, "ASSISTANT_CONTEXT_INVALID",
                                "ASSISTANT_CONTEXT_INVALID: context 必须是对象")
    agent = payload.get("agent") or ops_assistant.DEFAULT_AGENT
    agent_ids = {str(a.get("id")) for a in ops_assistant.AGENTS}
    if not isinstance(agent, str) or agent not in agent_ids:
        return _assistant_error(trace_id, 400, "ASSISTANT_SELECTION_INVALID",
                                "ASSISTANT_SELECTION_INVALID: 未知 Agent")
    settings = request.app.state.settings
    opts = ops_assistant.options(settings)
    model = payload.get("model") or opts.get("default_model")
    if not opts.get("available"):
        LOGGER.info("trace_id=%s assistant_chat agent=%s model=%s msg_len=%d status=503 reason=%s",
                    trace_id, agent, model, len(message), opts.get("reason"))
        return _assistant_error(trace_id, 503, "ASSISTANT_UNAVAILABLE",
                                "AI 服务暂不可用，请稍后重试", agent=agent, model=model,
                                degraded=True)
    model_ids = {str(m.get("id")) for m in (opts.get("models") or [])
                 if isinstance(m, dict)}
    if not isinstance(model, str) or model not in model_ids:
        return _assistant_error(trace_id, 400, "ASSISTANT_SELECTION_INVALID",
                                "ASSISTANT_SELECTION_INVALID: 未知模型")
    raw_actions = payload.get("allowed_actions") or []
    if not isinstance(raw_actions, list):
        return _assistant_error(trace_id, 400, "ASSISTANT_CONTEXT_INVALID",
                                "ASSISTANT_CONTEXT_INVALID: allowed_actions 必须是数组")
    allowed_actions = {str(a).strip() for a in raw_actions
                       if isinstance(a, str) and str(a).strip()}
    timeout = float(getattr(settings, "ops_assistant_timeout_seconds", 30.0))

    executor = getattr(request.app.state, "ops_assistant_executor", None)
    if executor is None:
        llm = getattr(request.app.state, "llm_no_retry", None)
        if llm is None:
            return _assistant_error(trace_id, 503, "ASSISTANT_UNAVAILABLE",
                                    "AI 服务暂不可用，请稍后重试", agent=agent, model=model,
                                    degraded=True)

        async def executor(messages):  # type: ignore[no-redef]
            chunks: list[str] = []
            async for piece in llm.stream_text(messages, max_tokens=1024):
                if piece:
                    chunks.append(piece)
            return "".join(chunks)

    try:
        data = await ops_assistant.answer(
            message, context, executor=executor, model=model, agent=agent,
            allowed_actions=allowed_actions, timeout_seconds=timeout)
    except ops_assistant.AssistantRateLimited:
        LOGGER.info("trace_id=%s assistant_chat agent=%s model=%s msg_len=%d status=429",
                    trace_id, agent, model, len(message))
        return _assistant_error(trace_id, 429, "ASSISTANT_RATE_LIMITED",
                                "AI 服务繁忙，请稍后重试", agent=agent, model=model,
                                degraded=True)
    except ops_assistant.AssistantUnavailable as exc:
        LOGGER.info("trace_id=%s assistant_chat agent=%s model=%s msg_len=%d status=503 code=%s",
                    trace_id, agent, model, len(message), exc.code)
        return _assistant_error(trace_id, 503, "ASSISTANT_UNAVAILABLE",
                                "AI 服务暂不可用，请稍后重试", agent=agent, model=model,
                                degraded=True)
    except Exception as exc:  # noqa: BLE001 —— 不把异常原文回给调用方
        LOGGER.warning("trace_id=%s assistant_chat internal_error=%s", trace_id, type(exc).__name__)
        return _assistant_error(trace_id, 503, "ASSISTANT_UNAVAILABLE",
                                "AI 服务暂不可用，请稍后重试", agent=agent, model=model,
                                degraded=True)

    LOGGER.info("trace_id=%s assistant_chat agent=%s model=%s msg_len=%d reply_len=%d steps=%d status=200",
                trace_id, agent, model, len(message), len(data.get("reply") or ""),
                len(data.get("suggested_steps") or []))
    return JSONResponse(content={"code": 200, "message": "success", "data": data},
                        headers={"X-Trace-Id": trace_id})


# ---------------------------------------------------------------------------
# 规则质量账本只读接口（admin 内部代理，浏览器不直连）
# ---------------------------------------------------------------------------

QUALITY_DEFAULT_DAYS = 30
QUALITY_MAX_DAYS = 365
QUALITY_WINDOW_INVALID_CODE = 40002
QUALITY_DB_UNAVAILABLE_CODE = 50302


def _quality_reader_config(settings):
    """质量账本只读连接配置：只取 ops_reader 口令，不把 writer 口令带进只读查询。"""
    import os

    from app import db_ops

    password = (os.environ.get("MALL_OPS_READER_PASSWORD") or "").strip()
    if not password:
        raise db_ops.DbError("缺环境变量 MALL_OPS_READER_PASSWORD（口令只走环境变量，⛔ 不进文件/日志）")
    return db_ops.DbConfig(
        host=settings.ops_db_host,
        port=settings.ops_db_port,
        database=settings.ops_db_name,
        reader_password=password,
    )


def _load_quality_rows(settings, days: int) -> list[dict]:
    from app import db_ops
    from jobs import ops_quality_ledger

    cfg = _quality_reader_config(settings)
    conn = db_ops.open_reader(cfg)
    try:
        return ops_quality_ledger.load_rows(
            lambda sql, params: db_ops.scan(conn, sql, params), days=days)
    finally:
        conn.close()


@router.get("/ops/quality/ledger", response_model=None)
async def ops_quality_ledger(request: Request, days: int = QUALITY_DEFAULT_DAYS) -> JSONResponse:
    """规则质量账本（只读）：复用 `app.ops_quality` 聚合口径，支持按 detected_at 时间窗查询。"""
    trace_id = uuid4().hex
    if not _internal_token_ok(request):
        return _unauthorized(trace_id)
    if days < 1 or days > QUALITY_MAX_DAYS:
        return _workflow_error(trace_id, 400, QUALITY_WINDOW_INVALID_CODE,
                               f"QUALITY_WINDOW_INVALID: days 必须是 1~{QUALITY_MAX_DAYS} 的整数")

    settings = request.app.state.settings
    loader = getattr(request.app.state, "ops_quality_rows_loader", None)
    from app import db_ops
    try:
        rows = loader(days) if loader is not None else _load_quality_rows(settings, days)
    except db_ops.DbError as exc:
        LOGGER.warning("trace_id=%s quality ledger db config error: %s", trace_id, type(exc).__name__)
        return _workflow_error(trace_id, 503, QUALITY_DB_UNAVAILABLE_CODE, "质量账本库不可用")
    except Exception as exc:  # noqa: BLE001 —— 不把异常原文回给调用方
        LOGGER.warning("trace_id=%s quality ledger unavailable: %s", trace_id, type(exc).__name__)
        return _workflow_error(trace_id, 503, QUALITY_DB_UNAVAILABLE_CODE, "质量账本暂不可用")

    from app import ops_quality, ops_rules

    # AG-P2 · 09 §4.1：FALSE_POSITIVE 按原因聚合（只读）；读取失败/未注入时降级为空（不编造）
    fp_loader = getattr(request.app.state, "ops_quality_fp_reason_loader", None)
    if fp_loader is None:
        def _default_fp_loader(days_arg: int) -> dict:
            from jobs import ops_quality_ledger as _qledger

            cfg = _quality_reader_config(settings)
            conn = db_ops.open_reader(cfg)
            try:
                return _qledger.load_false_positive_reasons_by_rule(
                    lambda sql, params: db_ops.scan(conn, sql, params), days_arg)
            finally:
                conn.close()
        fp_loader = _default_fp_loader
    try:
        fp_reasons = fp_loader(days) or {}
    except Exception:  # noqa: BLE001 —— 原因聚合失败不拖垮主账本（new 字段退化为空）
        LOGGER.warning("trace_id=%s quality fp reason aggregation failed", trace_id, exc_info=True)
        fp_reasons = {}
    # unknown_count：首版无检测作业持久化上报源 ⇒ 读可选注入/读取器，缺省为 0（不编造）
    unknown_loader = getattr(request.app.state, "ops_quality_unknown_loader", None)
    try:
        unknown_counts = (unknown_loader(days) if unknown_loader is not None else {}) or {}
    except Exception:  # noqa: BLE001
        LOGGER.warning("trace_id=%s quality unknown_count loader failed", trace_id, exc_info=True)
        unknown_counts = {}

    ledger = ops_quality.build_ledger(rows, known_rule_ids=ops_rules.RULES_BY_ID.keys(),
                                      unknown_counts=unknown_counts,
                                      false_positive_reasons=fp_reasons)
    payload = ops_quality.ledger_as_dict(ledger)
    payload["generated_at"] = dt.datetime.now().astimezone().isoformat(timespec="seconds")
    payload["window"] = {"days": days}
    payload["source"] = "ops_incident"
    return JSONResponse(content={"code": 200, "message": "success", "data": payload},
                        headers={"X-Trace-Id": trace_id})
