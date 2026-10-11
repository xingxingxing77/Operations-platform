"""批295 · 战役 C3 实证工装：**把每一类降级/零结果真造一次**，再让 `jobs/problem_stats.py` 数出来。

零花费（⛔ 一次真模型调用都不发）：三条免费路子 + 一枚本地假 LLM。

| 相位 | 造的是哪一格 | 怎么造的（⛔ 不改共享数据、不动别人的容器） |
|---|---|---|
| P1 | `rerankApplied=false` + `rerankReason` | L1 sidecar `:8011` **不起** ⇒ 精排那一跳真连不上（不是配置里的假开关） |
| P2 | `channel-degraded` | 递一枚**不透明票**（非三段 JWT）+ Java 没起 ⇒ 回源问不到（`app/ticket.py:86`） |
| P3 | `shop-not-found`（零结果族） | 问一件店里没有的品目 ⇒ `card_items` 零候选 ⇒ 固定话术、**零 LLM**（`app/agents/cs.py:224`） |
| P4 | `policy-channel-unavailable` | 把检索通道摘掉（`app.state.search = None` = 生产里"没配 es-base-url"那一档，`app/main.py:394` 同一条件） |
| P5 | `first-token-fail` | LLM 基址换成**没人听的端口** ⇒ 首 token 前就抛（连接拒绝，⛔ 不出公网、不花钱） |
| P6 | `llm-empty-reply` | 本地假 LLM 回 `finish_reason=stop` + **零内容 delta** |
| P7 | `mid-stream-error` | 本地假 LLM 吐出一段正文后**发一条畸形帧**（头已发出 ⇒ 只能落在 done 帧） |

每条都同时取**三处读数**（同义性就靠这三处对齐）：HTTP 响应头 `X-AI-Fallback`、SSE `done` 帧的
`aiFallback`、以及账本 `data/problems.jsonl` 新增那一行的 `kind`。

⚠️ P4/P5/P6/P7 动的是**本进程内的装配对象**（假基址 / 摘通道），⛔ 不是生产语义的改动 ——
台账里要按「工装造出的降级」引用，不许读成"线上正在发生"。

用法（仓根 mall-ai 下，先起 ES + Nacos + ollama，Java 与 L1 都**不要**起）::

    source ../.qoder-tmp/b236/ai-env.sh
    .venv/Scripts/python.exe probes/p14_fallback_observability.py > ../.qoder-tmp/b295/mall-ai-live.log 2>&1
"""

from __future__ import annotations

import asyncio
import json
import os
import sys
import threading
import time
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.llm import LlmStream  # noqa: E402
from app.main import app as AI_APP  # noqa: E402
from app.problem_ledger import PROBLEMS  # noqa: E402
from app.security.ai_ticket import sign_ticket  # noqa: E402

BASE_PORT = 8120
STUB_PORT = 8121

#: 零花费闸要**一并替换**的"装配期持有者"（名字取自 `app.state`）：这七枚在 lifespan 里各自
#: `Xxx(app.state.llm_no_retry)` 把原件抓进 `self._llm` ⇒ 只换 `app.state.*` 换不到它们。
#: ⚠️ 必须与源码同步：`grep -rn "self\._llm = " app --include=*.py`（当前 **7** 处）；
#: `tests/test_zero_cost_gate_covers_all_llm_holders.py` 守门 —— 新增第八枚会把门禁打红。
HOLDERS = ("analyzer", "insight", "summary", "l2", "marketing", "suggester", "text2sql")
DEAD_PORT = 8129          # 没人听 ⇒ 连接拒绝 = 首 token 前失败
SCOPE = ("chat", "search")

#: 假 LLM 的返回模式（P6/P7 在跑的过程中改这个字典，⛔ 不改 app/ 下任何语义）
STUB_MODE = {"v": "empty"}


def _sse_chunk(delta: dict, finish: str | None) -> str:
    body = {"id": "chatcmpl-probe", "object": "chat.completion.chunk", "created": int(time.time()),
            "model": "stub", "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
    return f"data: {json.dumps(body, ensure_ascii=False)}\n\n"


def _build_stub_app():
    """一枚只服务 `POST /v1/chat/completions` 的本地假 OpenAI（⛔ 不出公网、⛔ 不花钱）。"""
    from starlette.applications import Starlette
    from starlette.responses import JSONResponse, StreamingResponse
    from starlette.routing import Route

    async def completions(request):  # noqa: ARG001
        mode = STUB_MODE["v"]

        async def gen():
            if mode == "empty":
                # 零内容 delta + finish_reason=stop ⇒ 走到 main.py:1071 那一档
                yield _sse_chunk({}, "stop")
            elif mode == "midfail":
                yield _sse_chunk({"content": "这件商品"}, None)
                yield "data: {这段不是合法 JSON\n\n"      # 头已发出 ⇒ 只能落 done(error)
            else:
                yield _sse_chunk({"content": "好的"}, None)
                yield _sse_chunk({}, "stop")
            yield "data: [DONE]\n\n"

        return StreamingResponse(gen(), media_type="text/event/stream")

    async def health(request):  # noqa: ARG001
        return JSONResponse({"code": 200})

    return Starlette(routes=[Route("/v1/chat/completions", completions, methods=["POST"]),
                             Route("/health", health, methods=["GET"])])


def _start_stub() -> threading.Thread:
    import uvicorn

    async def run() -> None:
        srv = uvicorn.Server(uvicorn.Config(_build_stub_app(), host="127.0.0.1", port=STUB_PORT,
                                            log_level="warning"))
        await srv.serve()

    t = threading.Thread(target=lambda: asyncio.run(run()), daemon=True, name="stub-llm")
    t.start()
    return t


def _ledger_rows() -> int:
    p = PROBLEMS.path
    return len(p.read_text(encoding="utf-8").splitlines()) if p.exists() else 0


def _frame_field(body: str, key: str) -> str | None:
    """从 `done` 帧里取一个字段的原文（⛔ 不做整包 JSON 解码的假设：帧形状就是契约）。"""
    for block in body.split("\n\n"):
        if block.startswith("event: done") or '"finishReason"' in block:
            for line in block.split("\n"):
                if line.startswith("data:"):
                    try:
                        return str(json.loads(line[5:].strip()).get(key))
                    except json.JSONDecodeError:
                        return None
    return None


async def main() -> int:
    import uvicorn

    print(f"# p14 前置体检 ledger行数(跑前)={_ledger_rows()} path={PROBLEMS.path}")
    print(f"# esBase={os.environ.get('MALL_AI_DATA_ID', 'mall-ai-dev.yaml')} "
          f"ollamaUp={_port_open(11434)} esUp={_port_open(9200)} sidecar8011Up={_port_open(8011)} "
          f"java8080Up={_port_open(8080)}")

    server = uvicorn.Server(uvicorn.Config(AI_APP, host="127.0.0.1", port=BASE_PORT,
                                           log_level="warning"))
    task = asyncio.create_task(server.serve())
    for _ in range(80):
        await asyncio.sleep(0.5)
        if server.started:
            break
    if not server.started:
        print("P0 FAIL：mall-ai 没起来（看上面的日志）")
        return 1

    stub_thread = _start_stub()
    await asyncio.sleep(1.5)
    # 🔴 零花费闸（本工装第二枪现证的缺口）：**装配一完成就把 `state.llm` 换成本地假 LLM**，
    #    ⛔ 不许等 P5 才换 —— 那时 P3/P8 里任何一句被判成闲聊的问话都会打到公网 StepFun 真花钱
    #    （第二枪就是这么漏了三发 `plain-llm`，读数在 run3.log 的成本行里）。
    STUB_MODE["v"] = "ok"
    AI_APP.state.llm = LlmStream(_settings_with(f"http://127.0.0.1:{STUB_PORT}/v1"))
    # 🔴 第二枪现证：只换 `state.llm` **刹不住**——`run5` 里仍有一发公网 200 落在 `plan=fixed`（零生成）
    #    那一轮 ⇒ shop/policy 那些腿用的是**快失败那枚** `llm_no_retry`（`main.py:152`，洞察/分析/L2/改写共用）。
    #    ⇒ 闸必须**两枚都换**，缺一就有真账单。
    AI_APP.state.llm_no_retry = LlmStream(_settings_with(f"http://127.0.0.1:{STUB_PORT}/v1"),
                                          max_retries=0)
    # 🔴 欠账批③（⑤#3）：上面两行只换到了 `app.state.*` 那两枚**引用** —— 但全仓有 **七枚**组件是
    #    **装配期**就把 `llm_no_retry` 的**原件**抓进自己的 `self._llm` 的（`app/main.py:163-232` 逐个
    #    `Xxx(app.state.llm_no_retry)`）：analyzer / insight / summary / l2 / marketing / suggester / text2sql。
    #    不换它们 ⇒ 它们真跑起来照样打公网（`run5`/`run6` 各漏的那 1 发就是这么来的）。
    #    ⚠️ 名单必须与源码同步：`grep -rn "self\._llm = " app --include=*.py`（当前 **7** 处）。
    #    `tests/test_zero_cost_gate_covers_all_llm_holders.py` 会在有人新增第八枚时把门禁打红。
    for _n in HOLDERS:
        _obj = getattr(AI_APP.state, _n, None)
        if _obj is not None:
            _obj._llm = AI_APP.state.llm_no_retry
    # 🔴 **闸的自检（fail-loud）**：漏换一枚就是真账单 ⇒ 当场核对七枚都**就是**那枚本地桩，
    #    对不上就中止，⛔ 不带着漏子往下跑（`run5`/`run6` 那两发就是这么漏掉的）。
    _leaks = [n for n in HOLDERS
              if getattr(getattr(AI_APP.state, n, None), "_llm", None) is not AI_APP.state.llm_no_retry]
    if _leaks:
        print(f"P0 FAIL：零花费闸漏了 {_leaks}（它们仍抓着真 LLM ⇒ 会打公网），先补 HOLDERS 再跑")
        await _shutdown(server, task)
        return 1

    secret = os.environ.get("MALL_AI_TICKET_SECRET") or ""
    if not secret:
        print("P0 FAIL：MALL_AI_TICKET_SECRET 不在环境里 ⇒ 没法本地签票（source .qoder-tmp/b236/ai-env.sh）")
        await _shutdown(server, task)
        return 1
    def mk(sid):
        """每相位一枚票。`sid` 是**服务端权威会话号**（见
        `tests/test_chat_stream.py::test_thread_id_comes_from_the_ticket_not_the_body`）⇒ 复用同一个 sid
        会把上一相位的追问/换题槽位带进来，读数就变了（本工装第一枪就栽在这儿：P3 的
        「会飞的扫帚」被 P2 挂上的导购话题接走，回成了 `clarify` 而不是 `shop-not-found`）。"""
        return sign_ticket(secret, 1, sid, SCOPE, ttl_seconds=600)
    base = f"http://127.0.0.1:{BASE_PORT}"
    rows_before = _ledger_rows()
    out: list[dict] = []

    async with httpx.AsyncClient(timeout=40.0, trust_env=False) as c:
        # ---- P1 精排回落（L1 sidecar 不起）
        r = await c.post(f"{base}/retrieval/search", headers={"X-AI-Ticket": mk("probe-p1")},
                         json={"query": "蓝牙耳机", "corpus": "product"})
        d = (r.json().get("data") or {})
        out.append({"phase": "P1", "cause": "rerankApplied=false", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "rerankApplied": d.get("rerankApplied"), "rerankReason": d.get("rerankReason"),
                    "hits": len(d.get("hits") or []), "reason": d.get("reason")})

        # ---- P2 票通道断（不透明票 + Java 没起）⇒ channel-degraded
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": "opaque-ticket-not-a-jwt"},
                         json={"content": "你好呀", "sessionId": "probe-b295"})
        body = r.text
        out.append({"phase": "P2", "cause": "channel-degraded", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(body, "aiFallback"),
                    "doneFinish": _frame_field(body, "finishReason")})

        # ---- P3 零结果（店里没有的品目，零 LLM）
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk("probe-p3")},
                         json={"content": "推荐一款会飞的扫帚，预算 300 元", "sessionId": "probe-p3"})
        body = r.text
        out.append({"phase": "P3", "cause": "shop-not-found", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(body, "aiFallback"),
                    "doneFinish": _frame_field(body, "finishReason"),
                    "cardFrames": body.count("event: card")})

        # ---- P9 零结果族的**导购那头**：`shop-not-found`（槽位填满 + 检索零候选 ⇒ 固定话术、零 LLM）
        # 🔴 为什么要槽位填满：A4 的追问闸按 `REQUIRED`（预算/场景/品类，`shopping_guide.missing`）拦，
        #    缺槽位就回 `clarify` 而不是去检索 ⇒ 本工装第一、二枪的「会飞的扫帚」都停在 `clarify`
        #    （类目词表来自 Java 侧、本批按最小必要集没起 ⇒ 词表空，`归一按空词表起步`）。
        #    品类/场景用 `CATEGORY_WORDS`/`SCENE_WORDS` 里的**字面词**，⛔ 不依赖词表。
        for i, ask in enumerate(("推荐一款 50 元以内办公用的笔记本电脑",
                                 "推荐一款 30 元以内运动用的蓝牙耳机")):
            r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk(f"probe-p9-{i}")},
                             json={"content": ask, "sessionId": f"probe-p9-{i}"})
            out.append({"phase": f"P9.{i}", "cause": "shop-not-found 尝试", "http": r.status_code,
                        "fallbackHeader": r.headers.get("x-ai-fallback"),
                        "doneAiFallback": _frame_field(r.text, "aiFallback"),
                        "doneFinish": _frame_field(r.text, "finishReason"),
                        "cardFrames": r.text.count("event: card"), "content": ask})

        # 🔴 这一格存在的理由只有一个：它和 P4 的 `policy-channel-unavailable` 长得一样（都"没答案"），
        #    但在观测口径里是**两件事** —— 一个是按设计答不出，一个是通道坏了。混读就会把设计当故障。
        # ---- P8 零结果族的**另一头**：政策确实没有 ⇒ `policy-not-found`（⛔ 不是降级、不带 fallback 头）
        for i, ask in enumerate(("退货运费谁承担", "保修期过了还能修吗", "换货要几天能到",
                                 "退款要几天到账")):
            r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk(f"probe-p8-{i}")},
                             json={"content": ask, "sessionId": f"probe-p8-{i}"})
            out.append({"phase": f"P8.{i}", "cause": "零结果族探测", "http": r.status_code,
                        "fallbackHeader": r.headers.get("x-ai-fallback"),
                        "doneAiFallback": _frame_field(r.text, "aiFallback"),
                        "doneFinish": _frame_field(r.text, "finishReason"), "content": ask})

        # ---- P10 图计划畸形 ⇒ `graph-error`（账本六档里最后一档的活体负例）
        # 🔴 为什么用替身图而不是去找一句真会崩的话：`graph-error` 的落点是 `main.py:916` 那个
        #    **整体兜底**（把 `ainvoke` 回来的计划消化坏掉的那条腿）⇒ 现实里它只在代码坏的时候出现，
        #    ⛔ 不许为造读数去改主干。这里让**真图跑完**再把计划换成畸形形状，其余一字不动。
        inner = AI_APP.state.cs_graph

        class _BadPlan:
            async def ainvoke(self, graph_input, config=None, **kw):
                cs = dict(await inner.ainvoke(graph_input, config, **kw))
                cs["replies"] = [{"wrong": "shape"}]   # `for kind, payload in plan` ⇒ ValueError
                return cs

            def __getattr__(self, name):
                return getattr(inner, name)

        AI_APP.state.cs_graph = _BadPlan()
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk("probe-p10")},
                         json={"content": "随便聊聊今天天气", "sessionId": "probe-p10"})
        out.append({"phase": "P10", "cause": "graph-error", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(r.text, "aiFallback"),
                    "doneFinish": _frame_field(r.text, "finishReason")})
        AI_APP.state.cs_graph = inner

        # ---- P4 政策通道断（把图里的检索通道摘掉 = 生产里"没配 es-base-url"那一档，`main.py:394` 同条件）
        # 🔺 图的 search 是**装配时闭包捕获**的（`build_graph` 的参数），改 `app.state.search` 不生效
        #    ⇒ 这里按同一套装配参数重挂一枚 search=None 的图，除通道外一字不动。
        from app.agents.cs import build_graph
        AI_APP.state.search = None
        AI_APP.state.cs_graph = build_graph(AI_APP.state.java, None, AI_APP.state.memory,
                                            l2=AI_APP.state.l2, marketing=AI_APP.state.marketing,
                                            checkpointer=AI_APP.state.checkpoint_saver)
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk("probe-p4")},
                         json={"content": "退款要几天到账", "sessionId": "probe-p4"})
        body = r.text
        out.append({"phase": "P4", "cause": "policy-channel-unavailable", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(body, "aiFallback"),
                    "doneFinish": _frame_field(body, "finishReason")})

        # ---- P5 首 token 失败（LLM 基址换成没人听的端口）
        AI_APP.state.llm = LlmStream(_settings_with(f"http://127.0.0.1:{DEAD_PORT}/v1"))
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk("probe-p5")},
                         json={"content": "随便聊聊今天天气", "sessionId": "probe-p5"})
        body = r.text
        out.append({"phase": "P5", "cause": "first-token-fail", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(body, "aiFallback"),
                    "doneFinish": _frame_field(body, "finishReason")})

        # ---- P6 模型零内容（假 LLM：stop 但 0 个 delta）
        AI_APP.state.llm = LlmStream(_settings_with(f"http://127.0.0.1:{STUB_PORT}/v1"))
        STUB_MODE["v"] = "empty"
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk("probe-p6")},
                         json={"content": "再说一句天气", "sessionId": "probe-p6"})
        body = r.text
        out.append({"phase": "P6", "cause": "llm-empty-reply", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(body, "aiFallback"),
                    "doneFinish": _frame_field(body, "finishReason"),
                    "deltaChars": body.count("event: delta")})

        # ---- P7 流中途异常（假 LLM：吐一段再发畸形帧）
        STUB_MODE["v"] = "midfail"
        r = await c.post(f"{base}/chat/stream", headers={"X-AI-Ticket": mk("probe-p7")},
                         json={"content": "再说一句天气", "sessionId": "probe-p7"})
        body = r.text
        out.append({"phase": "P7", "cause": "mid-stream-error", "http": r.status_code,
                    "fallbackHeader": r.headers.get("x-ai-fallback"),
                    "doneAiFallback": _frame_field(body, "aiFallback"),
                    "doneFinish": _frame_field(body, "finishReason")})

    await _shutdown(server, task)
    stub_thread.join(timeout=1)

    rows_after = _ledger_rows()
    print("# 逐相位读数")
    for o in out:
        print(json.dumps(o, ensure_ascii=False))
    print(f"# 账本行数 跑前={rows_before} 跑后={rows_after} ⇒ 本次新增 {rows_after - rows_before} 行")
    new = [json.loads(l) for l in PROBLEMS.path.read_text(encoding="utf-8").splitlines()][rows_before:]
    counts: dict[str, int] = {}
    for row in new:
        counts[row["kind"]] = counts.get(row["kind"], 0) + 1
    print(f"# 本次新增按 kind：{json.dumps(counts, ensure_ascii=False)}")
    print(f"# 新增行的 finishReason/error：{json.dumps([{'k': r['kind'], 'fr': r.get('finishReason'), 'err': r.get('error')} for r in new], ensure_ascii=False)}")
    return 0


def _port_open(port: int) -> bool:
    import socket
    s = socket.socket()
    s.settimeout(0.6)
    rc = s.connect_ex(("127.0.0.1", port))
    s.close()
    return rc == 0


def _settings_with(llm_base: str):
    """复制一枚只改 `llm_base_url` 的 Settings（`Settings` 是 **frozen dataclass** ⇒ 只能 `replace`；
    ⛔ 不动 `app.state.settings` 本体，别的相位要用原值）。"""
    import dataclasses

    return dataclasses.replace(AI_APP.state.settings, llm_base_url=llm_base)


async def _shutdown(server, task) -> None:
    server.should_exit = True
    try:
        await asyncio.wait_for(task, timeout=10)
    except (asyncio.TimeoutError, Exception):  # noqa: BLE001
        pass


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
