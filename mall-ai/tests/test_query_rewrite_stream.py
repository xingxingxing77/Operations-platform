"""批288 · 案 A 搭车的端到端两条（真走 `POST /chat/stream`，假 LLM 出脚本化 token）。

`test_query_rewrite.py` 证的是**解析与缓存语义**；本文件证的是**接线本身**：
① 第一轮回答里那行 `<rewrite>` 用户看不见，并且它**在第二轮真的变成检索式**（案 A 的定义就是"下一轮生效"）；
② 模型只吐改写行、正文 0 字 ⇒ 不许出现空气泡 —— 复用批224 那条降级形状，⛔ 不给前端新增形状。

钱：两条都是假 LLM，零真模型调用、零网络、零容器。
"""
from __future__ import annotations

import asyncio
from types import SimpleNamespace

import app.main as app_main
from app.agents import query_rewrite as qr
from app.agents.cs import build_graph
from conftest import open_stream, parse_frames
from test_query_rewrite import StubJava, StubMemory, StubSearch, UTTER

REWRITE = "500 元以内 跑步用 蓝牙耳机"
ANSWER = "这款 500 元以内的蓝牙耳机续航约三十小时。"


async def _never_disconnected():
    return False


def _wire(app, search):
    """把夹具里的"空装配图"（java/search=None）换成商品面替身 —— 其余装配一字不动。"""
    graph = build_graph(StubJava(), search, StubMemory())

    async def _aget_state(*a, **k):        # 续答通道要读快照：本轮不是续答 ⇒ 回空快照
        return SimpleNamespace(values={})

    graph.aget_state = _aget_state
    app.state.cs_graph = graph
    qr.cache._store.clear()
    return graph


async def test_rewrite_is_invisible_this_turn_and_becomes_the_query_next_turn(build_app, monkeypatch):
    app = build_app(pieces=(f"<rewrite>{REWRITE}</rewrite>", "\n" + ANSWER))
    search = StubSearch()
    _wire(app, search)

    status, _, body = await open_stream(app, content=UTTER)
    assert status == 200, status
    # ① 协议行不许出现在用户可见的任何一帧里
    assert "<rewrite>" not in body and "</rewrite>" not in body, body[:400]
    assert ANSWER in body, body[:400]
    kinds = [k for k, _ in parse_frames(body)]
    assert "card" in kinds, kinds                      # 卡片照常出

    assert search.queries == ["通勤 耳机"], search.queries   # 第一轮：逐字等于今天的行为

    # ② 同一 thread 再问一次 ⇒ 上一轮存的改写式变成这一轮的检索式
    status2, _, body2 = await open_stream(app, content=UTTER)
    assert status2 == 200, status2
    assert "<rewrite>" not in body2
    assert search.queries == ["通勤 耳机", REWRITE], search.queries
    # 第二轮的检索式是上一轮那条 ⇒ 取走之后本轮回答又产了一条新的（"一轮有效"= 每条只被用一次，
    # ⛔ 不是"缓存里最多只能存在一次"）。写反这条断言会把自己的语义钉错。
    assert len(qr.cache) == 1, len(qr.cache)


async def test_rewrite_only_turn_falls_back_instead_of_an_empty_bubble(build_app, monkeypatch):
    app = build_app(pieces=(f"<rewrite>{REWRITE}</rewrite>\n",))
    search = StubSearch()
    _wire(app, search)

    status, _, body = await open_stream(app, content=UTTER)
    assert status == 200, status
    assert "<rewrite>" not in body, body[:200]         # 正文一个都没有 ⇒ 用户看到的必须是降级话术
    assert app_main.FALLBACK_TEXT in body, body[:400]
    frames = parse_frames(body)
    done = [p for k, p in frames if k == "done"]
    assert done and done[-1].get("aiFallback") is True, done
    assert done[-1].get("finishReason") == "fallback", done[-1]
