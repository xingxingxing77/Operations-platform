# -*- coding: utf-8 -*-
"""MallOps 网关在 mall-ai 侧的入口（卡 M7 · routes_ops；04 §C0 触发 + §C1 SSE）。

白名单两件之一（另一件 = `main.py` 追加 `include_router` 一行）。两件事：

- `POST /ops/diagnose`（04 §D）：服务间触发口。内网令牌 **fail-closed**，比较形制照既有
  internal 口（复用 `main._internal_token_matches`）。P2 允许降级——mall-admin 不直调、由 CLI
  `jobs/ops_diagnose.py --run-id N` 拉起（04 §C0）；本端点因此**只受理 + 派发**，派发挂点
  `app.state.ops_diagnose_dispatch` 可注入（真件由部署面装配，⛔ 本模块不 import `jobs`）。
- `GET /ops/diagnosis/{runId}/events`（04 §C1）：SSE 实时事件流。票据校验走既有
  `resolve_ticket`（04 §A3/§6「复用 AI ticket 形制」）；一次性/60s/二次连接拒绝的判据归前端
  `ops-sse.spec.ts`（卡 M7 步骤 4），本侧只做有效性校验。事件从 `ops_diagnosis_event`
  （03 §3.8）读发；`Last-Event-ID` = seq，断线/进程重启从事件表重放（游标早于最小 seq
  ⇒ 从 0 重放、靠 seq 去重）。

🔴 事件**先落库再推流**（v1.5/v1.6 单写者口径）：本端点是"读库重放"，⛔ 不订阅进程内缓冲
（写事件的是 CLI 作业进程，与本服务不是一个进程）。
🔴 帧带 `id:{seq}`：浏览器据 SSE 规范自动在重连时回传 `Last-Event-ID`。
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
