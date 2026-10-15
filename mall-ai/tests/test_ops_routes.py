# -*- coding: utf-8 -*-
"""MO-M7c 判据：mall-ai 侧的 MallOps 网关入口（卡 M7 白名单两件；04 §C0/§C1）。

两件被测行为面：
- `POST /ops/diagnose`：服务间触发口——内网令牌 fail-closed（形制照既有 internal 口）。
- `GET /ops/diagnosis/{runId}/events`：SSE 事件流——票据校验走既有 `resolve_ticket`；
  事件从 `ops_diagnosis_event`（03 §3.8）读发；`Last-Event-ID` = seq 断线重放；
  帧带 `id:{seq}`（浏览器据此自动带 Last-Event-ID 重连）。

零服务：事件源与触发派发都用注入的假件（`app.state.ops_events_source` /
`app.state.ops_diagnose_dispatch`），不连 DB；票走 conftest 的 MockTransport（扮 portal）。

🔴 一次性/60s/二次连接拒绝的判据**不在这里**——卡 M7 步骤 4 明写归前端 `ops-sse.spec.ts`
（mall-ai 侧只做有效性校验，票形制复用 AI ticket，见 04 §A3/§6）。
"""

from __future__ import annotations

import logging

import httpx
import pytest

import app.routes_ops as routes_ops
from app.ops_events import EVENT_TYPES
from conftest import GOOD_TICKET, INTERNAL_TOKEN

RUN_ID = 123
# 04 §C1 v1.2 词表里必在的几类（多 Agent 增补 + 既有九类抽样）
C1_VOCABULARY = ("run_queued", "agent.started", "agent.handoff", "tool.completed",
                 "evidence.added", "agent.message", "agent.completed", "agent.failed",
                 "run_cancelled", "diagnosis_completed")

# 一批最小事件（终态 diagnosis_completed 收尾）
EVENTS = [
    {"run_id": RUN_ID, "seq": 1, "event_type": "run_queued", "agent_id": None, "task_id": None,
     "payload": {"runId": RUN_ID}},
    {"run_id": RUN_ID, "seq": 2, "event_type": "agent.started", "agent_id": "order",
     "task_id": "order-investigation",
     "payload": {"runId": RUN_ID, "agentId": "order", "role": "INVESTIGATOR",
                 "taskId": "order-investigation"}},
    {"run_id": RUN_ID, "seq": 3, "event_type": "diagnosis_completed", "agent_id": None,
     "task_id": None,
     "payload": {"runId": RUN_ID, "confidence": 0.82, "rootCauseCandidates": [],
                 "missingEvidence": []}},
]


def _fake_source(rows, *, calls=None):
    """事件源假件：形状 = 生产件的 `fetch(run_id, since_seq) -> list[dict]`。"""

    def fetch(run_id: int, since_seq: int) -> list[dict]:
        if calls is not None:
            calls.append((run_id, since_seq))
        return [r for r in rows if r["run_id"] == run_id and r["seq"] > since_seq]

    return fetch


def _install(app, rows, *, calls=None, dispatch=None) -> None:
    app.state.ops_events_source = _fake_source(rows, calls=calls)
    app.state.ops_sse_poll_interval = 0.0
    app.state.ops_sse_max_polls = 3
    if dispatch is not None:
        app.state.ops_diagnose_dispatch = dispatch


async def _sse(app, run_id, *, ticket=GOOD_TICKET, last_event_id=None):
    headers = {}
    if last_event_id is not None:
        headers["Last-Event-ID"] = str(last_event_id)
    params = {} if ticket is None else {"ticket": ticket}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        async with c.stream("GET", f"/ops/diagnosis/{run_id}/events", params=params,
                            headers=headers) as resp:
            body = ""
            async for chunk in resp.aiter_text():
                body += chunk
            return resp.status_code, dict(resp.headers), body


async def _trigger(app, *, token=INTERNAL_TOKEN, payload=None):
    headers = {} if token is None else {"X-Mall-Internal-Token": token}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        r = await c.post("/ops/diagnose", headers=headers,
                         json=payload if payload is not None else {"run_id": RUN_ID})
        return r.status_code, r.json()


# ---------------------------------------------------------------------------
# 1. 事件词表对齐（04 §C1 v1.2 ↔ ops_events.EVENT_TYPES）
# ---------------------------------------------------------------------------

def test_terminal_events_are_a_subset_of_the_C1_vocabulary():
    assert set(routes_ops.TERMINAL_EVENTS) <= set(EVENT_TYPES), \
        "流结束用的终态事件类型必须都在 §C1 词表里"


@pytest.mark.parametrize("name", C1_VOCABULARY)
def test_every_C1_v12_type_is_registered(name):
    assert name in EVENT_TYPES, f"{name} 是 §C1 v1.2 词表项，却不在 ops_events.EVENT_TYPES"


# ---------------------------------------------------------------------------
# 2. SSE 票据门（缺失/无效 ⇒ 401；有效 ⇒ 200 + text/event-stream + 真帧）
# ---------------------------------------------------------------------------

async def test_sse_without_ticket_is_rejected(build_app):
    app = build_app()
    _install(app, EVENTS)
    status, headers, _ = await _sse(app, RUN_ID, ticket=None)
    assert status == 401, f"缺票必须 401，实得 {status}"


async def test_sse_with_invalid_ticket_is_rejected(build_app):
    app = build_app(valid=False)
    _install(app, EVENTS)
    status, _, _ = await _sse(app, RUN_ID)
    assert status == 401


async def test_sse_with_valid_ticket_streams_the_frames(build_app):
    """阳性对照：有效票 + 事件表有行 ⇒ 200/SSE 头 + 逐帧（含 id/event/data 三行）。"""
    app = build_app()
    _install(app, EVENTS)
    status, headers, body = await _sse(app, RUN_ID)

    assert status == 200
    assert headers.get("content-type", "").startswith("text/event-stream")
    assert headers.get("x-accel-buffering") == "no", "SSE 必须禁止反代缓冲"
    assert "event: agent.started" in body
    assert "id: 2" in body
    assert '"runId":123' in body or '"runId": 123' in body


# ---------------------------------------------------------------------------
# 3. Last-Event-ID = seq 断线重放（游标之后才发）
# ---------------------------------------------------------------------------

async def test_last_event_id_replays_only_events_after_the_cursor(build_app):
    app = build_app()
    calls: list = []
    _install(app, EVENTS, calls=calls)
    status, _, body = await _sse(app, RUN_ID, last_event_id=2)

    assert status == 200
    assert calls and calls[0] == (RUN_ID, 2), f"事件源必须收到游标 2，实得 {calls[:1]}"
    assert "id: 3" in body
    assert "id: 1\n" not in body and "id: 2\n" not in body, "游标之前的帧不许重发"


async def test_missing_last_event_id_replays_from_the_beginning(build_app):
    app = build_app()
    calls: list = []
    _install(app, EVENTS, calls=calls)
    await _sse(app, RUN_ID)
    assert calls and calls[0] == (RUN_ID, 0), f"无游标必须从 0 起，实得 {calls[:1]}"


async def test_stream_closes_on_terminal_event_without_extra_polls(build_app):
    """终态事件到达即关流（⛔ 不无限 poll）：游标 2 ⇒ 首帧就是诊断定稿 ⇒ 只取一次。"""
    app = build_app()
    calls: list = []
    _install(app, EVENTS, calls=calls)
    await _sse(app, RUN_ID, last_event_id=2)
    assert len(calls) == 1, f"终态后不该再 poll，实得 {len(calls)} 次"


# ---------------------------------------------------------------------------
# 4. 票据防泄漏：票据值不进日志（网关/反代与应用日志排除票据参数）
# ---------------------------------------------------------------------------

async def test_ticket_value_never_enters_the_application_logs(build_app, caplog):
    """🔴 判据只钉**本应用**（logger 名以 `mall-ai` 开头）的日志。

    ⛔ 不扫 httpx/uvicorn 的访问日志：本判据走 in-process ASGITransport，httpx 客户端自身会把
    请求 URL（含 `?ticket=`）按 INFO 打一行 —— 那是**测试工装**的行，不是服务端访问日志；
    真正的「网关/反代访问日志排除票据参数」是部署面配置（04 §C1 的红线，前端 `.spec.ts` 另有判据）。
    """
    sentinel = "OPS-TICKET-SENTINEL-4271"
    app = build_app()          # portal 假件对任意非空票都判有效
    _install(app, EVENTS)
    with caplog.at_level(logging.DEBUG):
        status, _, _ = await _sse(app, RUN_ID, ticket=sentinel)
    assert status == 200, "这条判据要票被真处理过才有意义"
    app_records = [r.getMessage() for r in caplog.records if r.name.startswith("mall-ai")]
    assert all(sentinel not in msg for msg in app_records), \
        f"票据值出现在本应用日志里（04 §C1 防泄漏红线）：{app_records}"


# ---------------------------------------------------------------------------
# 5. 内部触发口 POST /ops/diagnose（令牌 fail-closed）
# ---------------------------------------------------------------------------

async def test_trigger_without_internal_token_is_rejected(build_app):
    app = build_app()
    _install(app, EVENTS)
    status, _ = await _trigger(app, token=None)
    assert status == 401


async def test_trigger_with_wrong_internal_token_is_rejected(build_app):
    app = build_app()
    _install(app, EVENTS)
    status, _ = await _trigger(app, token=INTERNAL_TOKEN + "-x")
    assert status == 401


async def test_trigger_with_correct_token_is_accepted(build_app):
    """阳性对照：正确内网令牌 ⇒ 202 受理 + 回显 run_id。"""
    app = build_app()
    _install(app, EVENTS)
    status, body = await _trigger(app)
    assert status == 202
    assert body["data"]["run_id"] == RUN_ID


async def test_trigger_dispatches_through_the_injected_hook(build_app):
    """派发挂点被调用（拿真 run_id）；⛔ 端点不自己 import jobs（P2 降级由 CLI 拉起）。"""
    seen: list = []

    def dispatch(run_id: int) -> dict:
        seen.append(run_id)
        return {"result": "DISPATCHED"}

    app = build_app()
    _install(app, EVENTS, dispatch=dispatch)
    status, body = await _trigger(app)
    assert status == 202
    assert seen == [RUN_ID], "派发挂点没拿到 run_id"
    assert body["data"]["dispatch"] == "inline"
