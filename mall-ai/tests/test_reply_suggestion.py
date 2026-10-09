"""批259 · 商家回复建议起草的判据（§8 第 9 行那格；🔴 只回文本、一个字节都不写库）。

三条守卫生死：
  G1 不编的具体形式 = 草稿里每串数字都必须在输入里逐字找得到（订单号/金额/日期/电话全靠数字承载）；
  G2 不许替商家承诺 = 禁词命中即整条不可用，且 reason 要带出撞了哪个词（可对账：是守卫拦的，不是模型坏了）；
  G3 失败不许回一句通用客气话顶上（那把「没做成」包装成「做成了但平庸」，与「解析不出 ≠ 中性」同族）。

变异位：HG1 摘掉数字可核 ⇒ G1 红 | HG2 禁词表清空 ⇒ G2 红 | HG3 空正文也去调模型 ⇒ G4 红
       | HG4 成本能力名不注册 ⇒ G6 红 | HG5 端点不校验内部凭据 ⇒ G7 红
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
    """HG1 的靶：模型写了个输入里根本没有的工单号 ⇒ 整条不可用，reason 里带出那串数字。
    ⚠️ 例句刻意**不含任何承诺词** —— 第一版写了「退款 30 元」，结果先撞 G2 禁词守卫，
    这条判据当时测的根本不是数字可核（是同批的变异轮才发现的，记进日志）。"""
    with pytest.raises(SuggestionUnavailable) as e:
        parse_suggestion(payload("已为您登记工单 88991122，稍后由店铺跟进。"), SOURCE)
    assert "invented-number:88991122" in str(e.value)


async def test_number_taken_from_the_input_is_allowed():
    """上一条的阳性对照：数字**来自输入**就必须放过去（否则守卫是在拦事实，不是在拦编造）。"""
    got = parse_suggestion(payload("您 2024 年买的这款耳机的问题我们记下了，会改进包装。"),
                           "小米耳机\n耳机很好，2024 年买的。")
    assert got.ok is True


async def test_forbidden_promise_blocks_and_reports_the_word():
    """HG2 的靶：承诺类词一个都不许出现，且 reason 要点名撞了哪个（可对账）。"""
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
    """HG3 的靶：空正文压根不该调模型（与 insight/analysis 的「证据不足不生成」同一条纪律）。"""
    llm = FakeLlm(pieces=(payload("不该被调用"),))
    got = await suggester(llm).draft("   ", "小米耳机")
    assert got.ok is False and got.reason == "empty-content"
    assert llm.calls == [], "空正文还去打模型 = 白花钱"


async def test_model_failure_becomes_unavailable_not_a_placeholder():
    llm = FakeLlm(raises=RuntimeError("429"))
    with pytest.raises(SuggestionUnavailable):
        await suggester(llm).draft(SRC, "小米耳机")


async def test_usage_is_recorded_under_its_own_capability():
    """HG4 的靶：这一格必须**单列**在成本账上（不注册进 CAPABILITIES 就永远不在账上，
    会被读成「这个能力没用过」）。"""
    LEDGER.reset()
    llm = FakeLlm(pieces=(payload("感谢反馈，我们会改进包装。"),))
    llm.last_usage = {"prompt_tokens": 40, "completion_tokens": 10, "total_tokens": 50}
    await suggester(llm).draft(SRC, "小米耳机")
    snap = LEDGER.snapshot()
    assert "reply_suggestion" in snap, "能力名没注册进 cost.CAPABILITIES"
    assert snap["reply_suggestion"]["calls"] == 1
    assert snap["reply_suggestion"]["total_tokens"] == 50


# ===== 端点面（内部凭据那一跳）=====

BODY = {"commentId": 7001, "content": SRC, "productName": "小米耳机"}


async def _post(app, *, token: str | None = "pytest-internal-token", body: dict | None = None):
    headers = {}
    if token:
        headers["X-Mall-Internal-Token"] = token
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        resp = await c.post("/analysis/reply-suggestion", headers=headers, json=body or BODY)
        return resp.status_code, dict(resp.headers), (resp.json().get("data") or {})


async def test_endpoint_requires_internal_token(build_app):
    """HG5 的靶：没有内部凭据就是 401，⛔ 不许"忘了校验也照样能用"。"""
    app = build_app()
    status, _, _ = await _post(app, token=None)
    assert status == 401
    status2, _, _ = await _post(app, token="wrong-token")
    assert status2 == 401


async def test_endpoint_returns_text_only_and_marks_failure_honestly(build_app, monkeypatch):
    """两档一起量：成功回 `ok=true` + 文本；不可用回 **200 + ok=false + X-AI-Fallback**（不是 5xx、
    也不是"回一句客气话"）。"""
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
    """入参守卫（不是模型守卫）：正文超 500 字在进模型之前就被 422 挡下 ⇒ 一次都不花钱。"""
    app = build_app()
    status, _, _ = await _post(app, body={**BODY, "content": "长" * 501})
    assert status == 422
