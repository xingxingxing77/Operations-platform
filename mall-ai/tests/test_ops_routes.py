# -*- coding: utf-8 -*-
"""mall-ai 侧运维诊断网关入口的单元测试，覆盖两个端点：

- `POST /ops/diagnose`：服务间触发入口，用内部令牌校验，校验失败即拒绝（fail-closed，与既有 internal 接口同一做法）。
- `GET /ops/diagnosis/{runId}/events`：SSE 事件流——票据校验复用 `resolve_ticket`；
  事件从 `ops_diagnosis_event` 表读取；请求头 `Last-Event-ID` 是 seq 游标，断线后只重放游标之后的事件；
  每帧带 `id:{seq}`，浏览器据此在重连时自动携带 Last-Event-ID。

测试不连数据库：事件源与触发派发都使用注入的假件（`app.state.ops_events_source` /
`app.state.ops_diagnose_dispatch`）；票据校验走 conftest 的 MockTransport（模拟 portal 响应）。

票据一次性、60 秒有效期、二次连接拒绝等校验不在本文件：那些属于前端 `ops-sse.spec.ts` 的测试范围
（mall-ai 侧只做有效性校验，票据复用 AI ticket 机制）。
"""

from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging

import httpx
import pytest

import app.routes_ops as routes_ops
from app.ops_events import EVENT_TYPES
from conftest import GOOD_TICKET, INTERNAL_TOKEN

RUN_ID = 123
# 运维事件词表中必须存在的类型（含多 Agent 事件与基础事件）；须与 ops_events.EVENT_TYPES 保持一致
C1_VOCABULARY = ("run_queued", "agent.started", "agent.handoff", "tool.completed",
                 "evidence.added", "agent.message", "agent.completed", "agent.failed",
                 "run_completed", "run_insufficient_evidence", "run_cancelling",
                 "run_cancelled", "diagnosis_completed", "llm.completed")

# 一批最小事件（diagnosis_completed 只是阶段完成，真正的终态是 run_completed）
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
    {"run_id": RUN_ID, "seq": 4, "event_type": "run_completed", "agent_id": None,
     "task_id": None, "payload": {"runId": RUN_ID, "final_status": 3}},
]


def _fake_source(rows, *, calls=None):
    """事件源的模拟实现，签名与生产实现一致：`fetch(run_id, since_seq) -> list[dict]`。"""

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


async def test_sse_fetch_runs_off_the_event_loop(build_app):
    """事件源 fetch（生产实现是同步 pymysql 读）必须经 to_thread 卸载到工作线程执行。

    ⛔ 直接在事件循环线程上跑：每次轮询期间整个进程的全部并发连接都被卡住
    （2026-11-01 批⑤修的缺陷；变异 = 摘掉 await asyncio.to_thread ⇒ 本用例红）。"""
    observed = {}
    calls = []

    def fetch(run_id, since_seq):
        calls.append((run_id, since_seq))
        try:
            asyncio.get_running_loop()
            observed["on_loop"] = True    # fetch 跑在带事件循环的线程上 = 阻塞循环
        except RuntimeError:
            observed["on_loop"] = False   # 工作线程没有运行中的循环 = 正确卸载
        return []

    app = build_app()
    app.state.ops_events_source = fetch
    app.state.ops_sse_poll_interval = 0.0
    app.state.ops_sse_max_polls = 1
    status, _, body = await _sse(app, RUN_ID)
    assert status == 200
    assert calls, "fetch 必须真实执行过（空跑 = 断言恒真）"
    assert observed["on_loop"] is False


# ---------------------------------------------------------------------------
# 1. 事件词表对齐（C1_VOCABULARY ↔ ops_events.EVENT_TYPES）
# ---------------------------------------------------------------------------

def test_terminal_events_are_a_subset_of_the_C1_vocabulary():
    assert set(routes_ops.TERMINAL_EVENTS) <= set(EVENT_TYPES), \
        "流结束用的终态事件类型必须都在 §C1 词表里"


def test_terminal_events_are_exactly_the_four_run_states():
    """终态集合 = 四个 run_*；diagnosis_completed 只是阶段完成（04 §I.3）。"""
    assert routes_ops.TERMINAL_EVENTS == frozenset({
        "run_completed", "run_failed", "run_insufficient_evidence", "run_cancelled"})
    assert "diagnosis_completed" not in routes_ops.TERMINAL_EVENTS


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
    """正常路径对照：有效票 + 事件表有数据 ⇒ 200、SSE 响应头、逐帧输出（每帧含 id/event/data 三行）。"""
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

def test_frame_ts_uses_create_time_and_falls_back_to_now_when_missing():
    """_frame 的 ts 口径：有 create_time 用事件原始时间；缺失才回退读取时刻。"""
    created = dt.datetime(2026, 12, 16, 22, 40, 23)
    row = {"run_id": RUN_ID, "seq": 1, "event_type": "run_queued", "agent_id": None,
           "task_id": None, "payload": {"runId": RUN_ID}, "create_time": created}
    frame = routes_ops._frame(row, "2099-01-01T00:00:00")
    data = json.loads(frame.split("data: ", 1)[1].strip())
    assert data["ts"] == created.isoformat()
    assert data["ts"] != "2099-01-01T00:00:00"

    row_without_time = dict(row)
    row_without_time.pop("create_time")
    frame2 = routes_ops._frame(row_without_time, "2099-01-01T00:00:00")
    data2 = json.loads(frame2.split("data: ", 1)[1].strip())
    assert data2["ts"] == "2099-01-01T00:00:00"


def test_frame_keeps_explicit_ts_from_payload():
    """实时帧 payload 里写入时带的 ts 不被 create_time 覆盖（data.setdefault 语义不变）。"""
    written = "2026-12-16T22:40:23.120"
    row = {"run_id": RUN_ID, "seq": 1, "event_type": "run_queued", "agent_id": None,
           "task_id": None, "payload": {"runId": RUN_ID, "ts": written},
           "create_time": dt.datetime(2026, 12, 16, 23, 0, 0)}
    frame = routes_ops._frame(row, "2099-01-01T00:00:00")
    data = json.loads(frame.split("data: ", 1)[1].strip())
    assert data["ts"] == written


async def test_replayed_frames_carry_event_create_time_as_ts(build_app):
    """重放帧的 ts 是事件 create_time，不是读取时刻；按 seq 去重与终态关流不回退。"""
    created = [
        dt.datetime(2026, 12, 16, 22, 40, 23),
        dt.datetime(2026, 12, 16, 22, 40, 24),
        dt.datetime(2026, 12, 16, 22, 40, 25, 120000),
    ]
    rows = [
        {"run_id": RUN_ID, "seq": 1, "event_type": "run_queued", "agent_id": None,
         "task_id": None, "payload": {"runId": RUN_ID}, "create_time": created[0]},
        {"run_id": RUN_ID, "seq": 2, "event_type": "agent.started", "agent_id": "order",
         "task_id": "order-investigation",
         "payload": {"runId": RUN_ID, "agentId": "order", "role": "INVESTIGATOR"},
         "create_time": created[1]},
        {"run_id": RUN_ID, "seq": 3, "event_type": "run_completed", "agent_id": None,
         "task_id": None, "payload": {"runId": RUN_ID, "final_status": 3},
         "create_time": created[2]},
    ]
    app = build_app()
    calls: list = []
    _install(app, rows, calls=calls)
    status, _, body = await _sse(app, RUN_ID, last_event_id=1)
    assert status == 200
    assert calls and calls[0] == (RUN_ID, 1), "Last-Event-ID 游标必须原样传给事件源"
    payloads = [json.loads(line[len("data: "):]) for line in body.splitlines()
                if line.startswith("data: ")]
    assert [p["seq"] for p in payloads] == [2, 3], "游标之前的帧不重发，事件按 seq 升序"
    assert [p["ts"] for p in payloads] == [created[1].isoformat(), created[2].isoformat()]
    assert len(calls) == 1, "终态帧到达后立即关流，不再 poll"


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
    """终态事件到达即关流：游标 2 时同批里有 diagnosis_completed + run_completed ⇒ 事件源只被调用一次。"""
    app = build_app()
    calls: list = []
    _install(app, EVENTS, calls=calls)
    await _sse(app, RUN_ID, last_event_id=2)
    assert len(calls) == 1, f"终态后不该再 poll，实得 {len(calls)} 次"


async def test_diagnosis_completed_does_not_close_the_stream(build_app):
    """阶段完成不是终态：只到 diagnosis_completed 时必须继续 poll 到上限，⛔ 提前关流。"""
    app = build_app()
    calls: list = []
    rows = [e for e in EVENTS if e["event_type"] != "run_completed"]
    _install(app, rows, calls=calls)
    await _sse(app, RUN_ID)
    assert len(calls) == 3, f"diagnosis_completed 后应继续 poll 到上限，实得 {len(calls)} 次"


# ---------------------------------------------------------------------------
# 4. 票据防泄漏：票据值不进日志（网关/反代与应用日志排除票据参数）
# ---------------------------------------------------------------------------

async def test_ticket_value_never_enters_the_application_logs(build_app, caplog):
    """本测试只检查 mall-ai 应用自身（logger 名以 `mall-ai` 开头）的日志。

    不扫描 httpx/uvicorn 的访问日志：本测试走 in-process ASGITransport，httpx 客户端自身会把
    请求 URL（含 `?ticket=`）按 INFO 打一行——那是测试工装的输出，不是服务端日志。
    "网关/反代访问日志排除票据参数"属于部署侧配置，另有前端 `.spec.ts` 测试覆盖。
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
    """正常路径对照：正确的内部令牌 ⇒ 202 受理，响应回显 run_id。"""
    app = build_app()
    _install(app, EVENTS)
    status, body = await _trigger(app)
    assert status == 202
    assert body["data"]["run_id"] == RUN_ID


async def test_trigger_dispatches_through_the_injected_hook(build_app):
    """验证派发挂点被调用且拿到真实 run_id；端点代码不直接 import jobs，降级执行由 CLI 侧负责拉起。"""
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


# ---------------------------------------------------------------------------
# L6-3 知识库内部只读口（admin 代理专用）
# ---------------------------------------------------------------------------

class _FakeRunbook:
    def __init__(self):
        self.calls = []

    async def search(self, q, *, page=1, page_size=20, index_revision=None):
        from app.retrieval.runbook import RunbookResult
        self.calls.append(("search", q, page, page_size, index_revision))
        if q == "empty":
            return RunbookResult(200, {"items": [], "page": page, "page_size": page_size,
                                       "total": 0, "index_revision": "7",
                                       "observed_at": "2026-10-24T00:00:00Z",
                                       "reason": "no-evidence"})
        return RunbookResult(200, {"items": [{"chunk_id": "RB-1:v1:s01-1:001"}],
                                   "page": page, "page_size": page_size, "total": 1,
                                   "index_revision": "7",
                                   "observed_at": "2026-10-24T00:00:00Z", "reason": None})

    async def detail(self, chunk_id, *, version=None, index_revision=None):
        from app.retrieval.runbook import RunbookResult
        self.calls.append(("detail", chunk_id, version, index_revision))
        if chunk_id == "gone":
            return RunbookResult(410, {"reason": "withdrawn"})
        return RunbookResult(200, {"chunk_id": chunk_id, "version": version, "content": "x"})


async def _get(app, path, *, token=INTERNAL_TOKEN, params=None):
    headers = {} if token is None else {"X-Mall-Internal-Token": token}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        resp = await c.get(path, params=params, headers=headers)
        return resp.status_code, resp.json()


async def test_runbook_search_requires_internal_token(build_app):
    app = build_app()
    app.state.runbook_client = _FakeRunbook()
    status, body = await _get(app, "/ops/internal/runbook/search", token=None, params={"q": "x"})
    assert status == 401


async def test_runbook_search_passes_filters_through(build_app):
    app = build_app()
    fake = _FakeRunbook()
    app.state.runbook_client = fake
    status, body = await _get(app, "/ops/internal/runbook/search",
                              params={"q": "支付回调", "page": 2, "page_size": 5,
                                      "index_revision": "7"})
    assert status == 200 and body["code"] == 200
    assert fake.calls == [("search", "支付回调", 2, 5, "7")]
    assert body["data"]["items"][0]["chunk_id"].startswith("RB-1:")


async def test_runbook_search_empty_is_reason_no_evidence(build_app):
    app = build_app()
    app.state.runbook_client = _FakeRunbook()
    status, body = await _get(app, "/ops/internal/runbook/search", params={"q": "empty"})
    assert status == 200
    assert body["data"]["reason"] == "no-evidence"


async def test_runbook_detail_distinguishes_withdrawn(build_app):
    app = build_app()
    fake = _FakeRunbook()
    app.state.runbook_client = fake
    ok_status, ok = await _get(app, "/ops/internal/runbook/chunks/RB-1:v1:s01-1:001",
                               params={"version": "v1"})
    assert ok_status == 200 and ok["data"]["version"] == "v1"
    gone_status, gone = await _get(app, "/ops/internal/runbook/chunks/gone")
    assert gone_status == 410 and gone["data"]["reason"] == "withdrawn"


async def test_runbook_unconfigured_es_is_503(build_app):
    app = build_app()
    import dataclasses
    app.state.settings = dataclasses.replace(app.state.settings, es_base_url=None)
    # 确保没有旧客户端残留
    if hasattr(app.state, "runbook_client"):
        delattr(app.state, "runbook_client")
    status, body = await _get(app, "/ops/internal/runbook/search", params={"q": "x"})
    assert status == 503 and body["data"]["reason"] == "search-unavailable"
