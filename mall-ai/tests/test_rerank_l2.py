"""A2.2 **L2 云端 listwise 精排**（`CloudListwiseReranker`）的判据。

与 `tests/test_rerank.py`（L1）同一套路：**全部离线**，模型那一侧用一个"逐发脚本化"的替身
（它站在 `app.llm.LlmStream.stream_text` 这处接缝上）。真云端那几发（含真 429）的读数在
`logs/2026-09-30-批72-L2云端listwise精排.md`，不在这里。

七条口径各自有牙：
  ① 生效时**只改顺序、不改条数**（回落态也一样断条数不变）；
  ② 并发闸：拉到 >5 才红，**红的是闸不是模型**（零云端调用）；
  ③ 429 收敛成 `http-429`（判据③ 的可见位）；
  ④ 熔断四口径：阈值 / 冷却 / 成功复位 / **熔断期内零请求**；
  ⑤ 回落 ⇒ 对外仍是 HTTP 200 + `X-AI-Fallback: true`（测到 `/chat/stream` 那一层）；
  ⑥ **唯一调用点**：全仓 `listwise_rerank(` 的调用点只有 A4 一处（白名单 = A4/A5）；
  ⑦ 日预算闸：闸内放行、闸外**不发请求**（阳性对照 + 变异见日志）。
"""

from __future__ import annotations

import asyncio
import json
import re
from pathlib import Path

import httpx
import pytest

from app.agents.cs import build_graph
from app.agents.shopping_guide import recommend
from app.java_client import ReadResult
from app.retrieval.rerank_l2 import MAX_CANDIDATES, CloudListwiseReranker
from app.retrieval.service import HybridSearch

APP = Path(__file__).resolve().parents[1] / "app"
EMBED = [0.0] * 1024


class StubLlm:
    """扮 `LlmStream`：`script` 逐发消费，元素是 err（抛）就抛，其余当正文。"""

    def __init__(self, script: list[object]) -> None:
        self.script = list(script)
        self.calls: list[dict] = []
        self.last_usage: dict | None = None

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append({"messages": messages, "max_tokens": max_tokens})
        item = self.script.pop(0) if self.script else ""
        if isinstance(item, Exception):
            self.last_usage = None
            raise item
        self.last_usage = {"total_tokens": 120}
        yield item


class RateLimited(Exception):
    """与 openai SDK 同形：状态码挂在异常上（`_reason_of` 就认这个字段）。"""
    status_code = 429


def _l2(script, **kw) -> CloudListwiseReranker:
    return CloudListwiseReranker(StubLlm(script), **kw)


# ---------- ① 只改顺序、不改条数 ----------

async def test_applied_reorders_and_keeps_count():
    out = await _l2(['{"order":[3,1,2]}']).listwise_rerank("降噪", [(11, "a"), (22, "b"), (33, "c")], 3)
    assert out.applied is True and out.reason is None
    assert out.ids == [33, 11, 22]
    assert len(out.ids) == 3                       # 🔴 只改顺序：条数与输入逐字相等


async def test_one_based_positions_are_mapped_back_to_real_ids():
    out = await _l2(["```json\n{\"order\": [3, 2]}\n```"]).listwise_rerank(
        "q", [(11, "a"), (22, "b"), (33, "c")], 3)
    assert out.ids == [33, 22, 11]                 # 没被排到的按上游原序补在后面


async def test_unknown_id_is_not_trusted():
    out = await _l2(['{"order":[99,1]}']).listwise_rerank("q", [(11, "a"), (22, "b")], 2)
    assert out.applied is False and out.reason == "bad-body"


async def test_candidate_pool_is_capped_at_max_candidates():
    llm = StubLlm(['{"order":[1]}'])
    docs = [(i, f"t{i}") for i in range(1, MAX_CANDIDATES + 4)]
    out = await CloudListwiseReranker(llm).listwise_rerank("q", docs, len(docs))
    assert len(out.ids) == len(docs)               # 条数仍不变：剩下的按原序接在后面
    sent = llm.calls[0]["messages"][1]["content"]
    assert f"{MAX_CANDIDATES + 1}." not in sent    # 只把前 10 条送进模型


# ---------- ② 并发闸 ----------

class BlockingLlm:
    """一直挂着直到 `release`：用来把并发窗口撑开。"""

    def __init__(self) -> None:
        self.release = asyncio.Event()
        self.started = 0
        self.last_usage = None

    async def stream_text(self, messages, max_tokens=None):
        self.started += 1
        await self.release.wait()
        self.last_usage = {"total_tokens": 100}
        yield '{"order":[1]}'


async def test_concurrency_gate_rejects_the_sixth_without_calling_model():
    llm = BlockingLlm()
    r = CloudListwiseReranker(llm, max_concurrency=5)
    parked = [asyncio.create_task(r.listwise_rerank("q", [(1, "a"), (2, "b")], 2)) for _ in range(5)]
    for _ in range(200):                            # 等这 5 发真的进到"在途"
        if llm.started >= 5:
            break
        await asyncio.sleep(0)
    assert llm.started == 5 and r.stats.in_flight == 5

    sixth = await r.listwise_rerank("q", [(1, "a"), (2, "b")], 2)
    # 🔴 红的是**闸**：理由是 concurrency-limited，且模型一侧的调用数**没有增加**
    assert sixth.applied is False and sixth.reason == "concurrency-limited"
    assert llm.started == 5 and r.stats.calls == 5

    llm.release.set()
    done = await asyncio.gather(*parked)
    assert all(d.applied for d in done) and r.stats.in_flight == 0


# ---------- ③ 429 收敛 ----------

async def test_rate_limit_maps_to_http_429():
    out = await _l2([RateLimited()]).listwise_rerank("q", [(11, "a")], 1)
    assert out.applied is False and out.reason == "http-429"


async def test_empty_generation_and_bad_json_both_degrade():
    assert (await _l2([""]).listwise_rerank("q", [(11, "a")], 1)).reason == "empty-generation"
    assert (await _l2(["抱歉，我无法完成"]).listwise_rerank("q", [(11, "a")], 1)).reason == "bad-body"


async def test_timeout_degrades():
    class Hang:
        last_usage = None

        async def stream_text(self, messages, max_tokens=None):
            await asyncio.sleep(5)
            yield '{"order":[1]}'

    out = await CloudListwiseReranker(Hang(), timeout_seconds=0.01).listwise_rerank("q", [(1, "a")], 1)
    assert out.applied is False and out.reason == "timeout"


# ---------- ④ 熔断四口径 ----------

async def test_circuit_opens_after_threshold_and_stops_calling():
    llm = StubLlm([RateLimited(), RateLimited(), RateLimited()])
    r = CloudListwiseReranker(llm, failure_threshold=2, cooldown_seconds=60.0, clock=lambda: 1000.0)
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).reason == "http-429"
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).reason == "http-429"
    assert r.circuit_open is True
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).reason == "circuit-open"
    assert len(llm.calls) == 2                     # 🔴 熔断期内零请求（不是每发白等一次超时）


async def test_circuit_closes_after_cooldown():
    now = {"t": 1000.0}
    llm = StubLlm([RateLimited(), '{"order":[1]}'])
    r = CloudListwiseReranker(llm, failure_threshold=1, cooldown_seconds=30.0, clock=lambda: now["t"])
    await r.listwise_rerank("q", [(1, "a")], 1)
    assert r.circuit_open is True
    now["t"] += 31.0
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).applied is True
    assert len(llm.calls) == 2                     # 冷却后真的重试了（不是永久熔断）


async def test_success_resets_failure_counter():
    llm = StubLlm([RateLimited(), '{"order":[1]}', RateLimited()])
    r = CloudListwiseReranker(llm, failure_threshold=2, clock=lambda: 1000.0)
    await r.listwise_rerank("q", [(1, "a")], 1)
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).applied is True
    await r.listwise_rerank("q", [(1, "a")], 1)    # 计数已复位 ⇒ 这一发还不到阈值
    assert r.circuit_open is False


# ---------- ⑦ 日预算闸（阳性对照 + 变异） ----------

async def test_daily_call_cap_blocks_without_calling_model():
    llm = StubLlm(['{"order":[1]}', '{"order":[1]}'])
    r = CloudListwiseReranker(llm, max_calls_per_day=1)
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).applied is True   # 阳性对照：闸内放行
    out = await r.listwise_rerank("q", [(1, "a")], 1)
    assert out.applied is False and out.reason == "budget-exhausted"
    assert len(llm.calls) == 1                     # 🔴 闸外**不发请求**（不是发完再报错）


async def test_daily_token_cap_accumulates_after_each_call():
    llm = StubLlm(['{"order":[1]}', '{"order":[1]}'])
    r = CloudListwiseReranker(llm, max_tokens_per_day=100)   # 单发 usage 记 120 ⇒ 一发就超
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).applied is True
    assert r.stats.tokens_today == 120
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).reason == "budget-exhausted"
    assert len(llm.calls) == 1


async def test_budget_rolls_over_on_a_new_day():
    day = {"d": "2026-09-30"}
    llm = StubLlm(['{"order":[1]}', '{"order":[1]}'])
    r = CloudListwiseReranker(llm, max_calls_per_day=1, today=lambda: day["d"])
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).applied is True
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).reason == "budget-exhausted"
    day["d"] = "2026-10-01"                        # 跨日 ⇒ 计数复位
    assert (await r.listwise_rerank("q", [(1, "a")], 1)).applied is True


# ---------- ⑥ 唯一调用点 + 不在热路径 ----------

ALLOWED_CONSUMERS = {"agents/shopping_guide.py", "analysis/comment_analysis.py"}   # A4 / A5


def test_single_call_site_and_only_in_allowed_consumers():
    """判据⑥（照批73 那条 `classify` 的做法）：只认**赋值/返回形状**的调用点，⛔ 不数字符串出现次数。"""
    call_sites, definitions, importers = [], [], set()
    for path in APP.rglob("*.py"):
        rel = path.relative_to(APP).as_posix()
        for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if re.search(r"\bdef listwise_rerank\(", line):
                definitions.append(f"{rel}:{lineno}")
            elif re.search(r"(?:return|=)\s*(?:await\s+)?(?:\w+\.)?listwise_rerank\(", line):
                call_sites.append(rel)
            if "rerank_l2" in line and re.search(r"^\s*(?:from|import)\s", line):
                importers.add(rel)
    assert len(definitions) == 1, definitions
    assert definitions[0].startswith("retrieval/rerank_l2.py"), definitions
    assert set(call_sites) <= ALLOWED_CONSUMERS, f"L2 出现了白名单外的调用点：{sorted(set(call_sites))}"
    assert len(call_sites) == 1, f"L2 的调用点不止一处（本批只有 A4）：{call_sites}"
    assert importers <= {"main.py", *ALLOWED_CONSUMERS}, importers


def test_not_referenced_by_the_search_hot_path():
    """判据③ 的代码级半边：`retrieval/service.py`（`/retrieval/search` 与 `/aiSearch` 共用的那条链）
    里对 L2 **零引用** —— generation 为 0 是结构事实，不是"这轮没跑到"。"""
    hot = (APP / "retrieval" / "service.py").read_text(encoding="utf-8")
    assert "rerank_l2" not in hot and "listwise" not in hot
    es = (APP / "retrieval" / "es_hybrid.py").read_text(encoding="utf-8")
    assert "rerank_l2" not in es and "listwise" not in es


class _EsStub:
    """扮 ES + Ollama：够 `/retrieval/search` 那一条链跑完。"""

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            body = json.loads(request.content.decode()) if request.content else {}
            if request.url.path.endswith("/api/embeddings"):
                return httpx.Response(200, json={"embedding": EMBED})
            if "terms" in body.get("query", {}):
                ids = body["query"]["terms"]["product_id"]
                return httpx.Response(200, json={"hits": {"hits": [
                    {"_id": str(i), "_source": {"product_id": i, "name": f"商品{i}",
                                                "sub_title": "副标题", "keywords": "关键词"}} for i in ids]}})
            ids = [1, 2] if "knn" in body else [2, 1]
            return httpx.Response(200, json={"hits": {"hits": [
                {"_id": str(i), "_source": {"product_id": i}} for i in ids]}})

        return httpx.MockTransport(handle)


class _RecordingLlm:
    def __init__(self) -> None:
        self.calls = 0
        self.last_usage = None

    async def stream_text(self, messages, max_tokens=None):
        self.calls += 1
        self.last_usage = {"total_tokens": 10}
        yield '{"order":[2,1]}'


async def test_real_retrieval_request_touches_l2_zero_times(build_app):
    """判据③ 的**两侧读数**：真发一发 `/retrieval/search`，一边读 HTTP 响应、一边读 L2 的调用数。

    ⛔ 不用 Langfuse 当仪器（那是批69，现在没起）：这里读的是 L2 自己的计数器 —— 它就是"这一跳有没有
    云端生成"的桩，比外部 trace 更直接。
    """
    from conftest import GOOD_TICKET

    app = build_app(scope=("search",))
    client = httpx.AsyncClient(transport=_EsStub().transport())
    app.state.search = HybridSearch(client, "http://es.test", "http://ollama.test", top_k=2)
    llm = _RecordingLlm()
    app.state.l2 = CloudListwiseReranker(llm)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        resp = await c.post("/retrieval/search", headers={"X-AI-Ticket": GOOD_TICKET},
                            json={"query": "降噪耳机", "corpus": "product"})
    assert resp.status_code == 200
    data = resp.json()["data"]
    assert len(data["hits"]) == 2 and data.get("fallback") is not True      # 这一侧：检索照常出结果
    assert llm.calls == 0 and app.state.l2.stats.calls == 0                 # 另一侧：L2 一次都没被调


# ---------- ⑤ 回落 ⇒ HTTP 200 + X-AI-Fallback（测到 /chat/stream 那一层） ----------

class _Mem:
    async def load(self, member_id):
        return {}, False

    async def save(self, member_id, prefs):
        return None


class _Java:
    async def product_detail(self, product_id):
        return ReadResult("product_detail", ok=True,
                          data={"product": {"productId": product_id, "name": f"耳机{product_id}",
                                            "subTitle": "副标题", "price": 199.0, "pic": "p.png"}})


class _Search:
    async def search_texts(self, query, corpus="product", *, top_k=None, meta_fields=None):
        # 同 A4 夹具：文本要与 query 有字面重叠（闸看的是这个词面），否则会被判 no-evidence
        return [{"id": 1, "text": f"{query} 耳机一", "score": 0.5, "meta": {}},
                {"id": 2, "text": f"{query} 耳机二", "score": 0.4, "meta": {}}]


SHOP_TEXT = "想买个通勤用的耳机，预算 500 以内"


async def _stream_with_l2(build_app, l2):
    from conftest import GOOD_TICKET, open_stream, parse_frames

    app = build_app()
    app.state.cs_graph = build_graph(_Java(), _Search(), _Mem(), l2=l2)
    status, headers, body = await open_stream(app, ticket=GOOD_TICKET, content=SHOP_TEXT)
    return status, headers, parse_frames(body)


def _card(frames) -> dict:
    return next(payload for name, payload in frames if name == "card")


async def test_l2_applied_reorders_cards_and_leaves_no_fallback_header(build_app):
    status, headers, frames = await _stream_with_l2(build_app, _l2(['{"order":[2,1]}']))
    assert status == 200
    assert headers.get("x-ai-fallback") is None            # 阳性对照：L2 生效时**不**打降级标记
    assert [it["productId"] for it in _card(frames)["items"]] == [2, 1]   # 🔴 生效时改序可观察


async def test_l2_fallback_is_http_200_with_ai_fallback_header(build_app):
    status, headers, frames = await _stream_with_l2(build_app, _l2([RateLimited()], failure_threshold=1))
    assert status == 200
    assert headers.get("x-ai-fallback") == "true"          # 判据⑤：降级走 200 + 响应头，不是 5xx
    items = _card(frames)["items"]
    assert [it["productId"] for it in items] == [1, 2]     # 回落态：上游顺序 + 条数不变
    assert len(items) == 2


# ---------- A4 接线（单元层，与图的那条路互证） ----------

async def test_recommend_without_l2_keeps_upstream_order():
    prefs = {"budget": 500, "scene": "通勤"}
    got = await recommend(_Search(), prefs, l2=None)
    assert [h["id"] for h in got["items"]] == [1, 2] and "reranked" not in got
    reranked = await recommend(_Search(), prefs, l2=_l2(['{"order":[2,1]}']))
    assert [h["id"] for h in reranked["items"]] == [2, 1] and reranked["reranked"] is True
    degraded = await recommend(_Search(), prefs, l2=_l2([RateLimited()]))
    assert [h["id"] for h in degraded["items"]] == [1, 2] and degraded["reranked"] is False
    assert degraded["rerankReason"] == "http-429"
