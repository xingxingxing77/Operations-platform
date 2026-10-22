"""商家回复建议起草的测试：只返回文本，不写任何数据库字段。

三条守卫：
  1. 不编造：草稿里每一串数字都必须在输入里逐字找得到（订单号/金额/日期/电话全靠数字承载）；
  2. 不许替商家承诺：禁词命中即整条判不可用，且 reason 要带出撞了哪个词（可回溯：是守卫拦的，不是模型坏了）；
  3. 失败不许回一句通用客气话顶上——那是把"没做成"包装成"做成了但平庸"。

各守卫都有专门用例盯住：数字可核、禁词表非空、空正文不调模型、成本能力名注册、端点校验内部令牌；
任何一条被拆掉，对应用例都会失败。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app import main as app_main
from app.chains.reply_suggestion import (FORBIDDEN, MAX_REPLY_CHARS, SuggestionUnavailable,
                                         ReplySuggester, parse_suggestion)
from app.cost import LEDGER
from conftest import install_llm

SRC = "物流太慢了，包装也破了，但耳机本身还行。"
SOURCE = f"小米耳机\n{SRC}"


class FakeLlm:
    def __init__(self, *, pieces=(), raises=None):
        self.calls: list[list[dict]] = []
        self._pieces = tuple(pieces)
        self._raises = raises

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append(list(messages))
        if self._raises is not None:
            raise self._raises
        for piece in self._pieces:
            yield piece


def suggester(llm, **kw) -> ReplySuggester:
    return ReplySuggester(llm, **kw)


def payload(reply: str) -> str:
    return json.dumps({"reply": reply}, ensure_ascii=False)


# ===== 守卫面 =====


async def test_happy_path_keeps_verifiable_numbers():
    llm = FakeLlm(pieces=(payload("感谢反馈，包装与物流的问题我们已反馈给店铺核实，耳机佩戴感欢迎再来聊聊。"),))
    got = await suggester(llm).draft(SRC, "小米耳机")
    assert got.ok is True and "核实" in got.text
    assert len(llm.calls) == 1


async def test_invented_number_is_rejected_and_named():
    """模型写了输入里根本不存在的工单号：整条判不可用，reason 里要带出那串数字。
    例句刻意不含任何承诺词——否则会先撞禁词守卫，这条用例测到的就不是数字可核了。"""
    with pytest.raises(SuggestionUnavailable) as e:
        parse_suggestion(payload("已为您登记工单 88991122，稍后由店铺跟进。"), SOURCE)
    assert "invented-number:88991122" in str(e.value)


async def test_number_taken_from_the_input_is_allowed():
    """上一条的补充用例：数字来自输入就必须放过去——守卫拦的是编造，不是事实。"""
    got = parse_suggestion(payload("您 2024 年买的这款耳机的问题我们记下了，会改进包装。"),
                           "小米耳机\n耳机很好，2024 年买的。")
    assert got.ok is True


async def test_forbidden_promise_blocks_and_reports_the_word():
    """承诺类词一个都不许出现，且 reason 要点名撞了哪个禁词，方便回溯是守卫拦的。"""
    for word in ("退款", "补偿", "保证"):
        with pytest.raises(SuggestionUnavailable) as e:
            parse_suggestion(payload(f"给您{word}，请放心。"), SOURCE)
        assert f"forbidden-promise:{word}" in str(e.value), word
    assert "退款" in FORBIDDEN, "禁词表被清空了？那这条判据就恒真了"


async def test_overlong_and_undersized_drafts_are_rejected():
    with pytest.raises(SuggestionUnavailable) as e:
        parse_suggestion(payload("好" * (MAX_REPLY_CHARS + 1)), SOURCE)
    assert "too-long" in str(e.value)
    with pytest.raises(SuggestionUnavailable) as e2:
        parse_suggestion(payload("谢谢"), SOURCE)
    assert "too-short" in str(e2.value)


async def test_fenced_json_still_parses_but_garbage_does_not():
    got = parse_suggestion("```json\n" + payload("感谢反馈，我们会改进包装。") + "\n```", SOURCE)
    assert got.ok is True
    for bad in ("", "not json at all", '{"other": 1}', "[1,2]"):
        with pytest.raises(SuggestionUnavailable):
            parse_suggestion(bad, SOURCE)


async def test_empty_content_never_spends_a_generation():
    """空正文根本不该调模型（与 insight/analysis 的"证据不足不生成"是同一条纪律）。"""
    llm = FakeLlm(pieces=(payload("不该被调用"),))
    got = await suggester(llm).draft("   ", "小米耳机")
    assert got.ok is False and got.reason == "empty-content"
    assert llm.calls == [], "空正文还去打模型 = 白花钱"


async def test_model_failure_becomes_unavailable_not_a_placeholder():
    llm = FakeLlm(raises=RuntimeError("429"))
    with pytest.raises(SuggestionUnavailable):
        await suggester(llm).draft(SRC, "小米耳机")


async def test_usage_is_recorded_under_its_own_capability():
    """这一能力的用量必须单独上账：能力名没注册进 cost.CAPABILITIES 就永远不会出现在成本统计里，
    会被误读成"这个能力没用过"。"""
    LEDGER.reset()
    llm = FakeLlm(pieces=(payload("感谢反馈，我们会改进包装。"),))
    llm.last_usage = {"prompt_tokens": 40, "completion_tokens": 10, "total_tokens": 50}
    await suggester(llm).draft(SRC, "小米耳机")
    snap = LEDGER.snapshot()
    assert "reply_suggestion" in snap, "能力名没注册进 cost.CAPABILITIES"
    assert snap["reply_suggestion"]["calls"] == 1
    assert snap["reply_suggestion"]["total_tokens"] == 50


# ===== 端点部分（内部令牌校验）=====

BODY = {"commentId": 7001, "content": SRC, "productName": "小米耳机"}


async def _post(app, *, token: str | None = "pytest-internal-token", body: dict | None = None):
    headers = {}
    if token:
        headers["X-Mall-Internal-Token"] = token
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        resp = await c.post("/analysis/reply-suggestion", headers=headers, json=body or BODY)
        return resp.status_code, dict(resp.headers), (resp.json().get("data") or {})


async def test_endpoint_requires_internal_token(build_app):
    """没有内部令牌就是 401，不允许"忘了校验也照样能用"。"""
    app = build_app()
    status, _, _ = await _post(app, token=None)
    assert status == 401
    status2, _, _ = await _post(app, token="wrong-token")
    assert status2 == 401


async def test_endpoint_returns_text_only_and_marks_failure_honestly(build_app, monkeypatch):
    """两种情况一起量：成功回 `ok=true` + 文本；不可用回 200 + ok=false + X-AI-Fallback 头
    （不是 5xx，也不是回一句客气话顶替）。"""
    app = build_app()
    install_llm(monkeypatch, pieces=(payload("感谢反馈，物流与包装的问题我们已反馈店铺核实。"),))
    status, headers, data = await _post(app)
    assert status == 200 and data["ok"] is True and data["suggestedReply"]
    assert data["model"] == "pytest-model", "回写/对账要用它（与评价分析同口径）"
    assert headers.get("x-ai-fallback") is None

    app2 = build_app()
    install_llm(monkeypatch, pieces=("这里没有可用的 JSON",))
    status2, headers2, data2 = await _post(app2)
    assert status2 == 200 and data2["ok"] is False, "解析不出结构必须明说没起草成"
    assert headers2.get("x-ai-fallback") == "true"
    assert not data2.get("suggestedReply"), "失败那一档不许夹一句占位客气话"


async def test_endpoint_rejects_oversized_content_by_contract(build_app):
    """入参校验（不是输出校验）：正文超 500 字在进入模型之前就被 422 挡下，不产生任何费用。"""
    app = build_app()
    status, _, _ = await _post(app, body={**BODY, "content": "长" * 501})
    assert status == 422
