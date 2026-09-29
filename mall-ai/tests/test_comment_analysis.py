"""A5：评价分析的判据（单元 + 端点）。

🔴 最要紧的两条：
  - **不编**：`keywords` 必须能在原文里逐字找到、`aspect` 必须在白名单里 —— 这是「不编」在 A5 里的可检验形式；
  - **没分析成 ≠ 中性**：不合规/不可用一律抛 `AnalysisUnavailable`，⛔ 不许拿默认值顶。
"""

from __future__ import annotations

import asyncio
import json

import httpx
import pytest
from openai import RateLimitError

from app import main as app_main
from app.analysis.comment_analysis import (ASPECTS, AnalysisUnavailable, CommentAnalyzer,
                                            parse_analysis)
from conftest import install_llm

SRC = '物流很快，包装完好。就是价格比别家贵了点，续航一般。'


class FakeLlm:
    def __init__(self, *, pieces=(), raises=None, delay=0.0):
        self.calls = []
        self._pieces = pieces
        self._raises = raises
        self._delay = delay

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append(list(messages))
        if self._delay:
            await asyncio.sleep(self._delay)
        if self._raises is not None:
            raise self._raises
        for piece in self._pieces:
            yield piece


def json_text(payload: dict) -> str:
    return json.dumps(payload, ensure_ascii=False)


GOOD = {'sentiment': 'positive', 'quality': 4,
        'aspects': [{'aspect': '物流', 'polarity': 'positive'}, {'aspect': '价格', 'polarity': 'negative'}],
        'keywords': ['物流很快', '续航']}


# ===== 单元档 =====


async def test_happy_path_parses_structured_result():
    llm = FakeLlm(pieces=(json_text(GOOD),))
    got = await CommentAnalyzer(llm).analyze(SRC, '小米8')

    assert (got.analyzed, got.sentiment, got.quality) == (True, 'positive', 4)
    assert got.aspects == GOOD['aspects'] and got.keywords == GOOD['keywords']
    assert len(llm.calls) == 1


async def test_keywords_not_in_source_are_dropped():
    """🔴 不编：模型"总结"出原文没有的词 ⇒ 丢掉（这是这条红线在 A5 的可检验形式）。"""
    payload = dict(GOOD, keywords=['物流很快', '屏幕很好', '性价比之王'])
    got = await CommentAnalyzer(FakeLlm(pieces=(json_text(payload),))).analyze(SRC)

    assert got.keywords == ['物流很快'], f'只该留原文里有的：{got.keywords}'


async def test_aspects_outside_the_whitelist_are_dropped():
    payload = dict(GOOD, aspects=[{'aspect': '物流', 'polarity': 'positive'},
                                  {'aspect': '玄学词', 'polarity': 'positive'},
                                  {'aspect': '价格', 'polarity': '想买'}])
    got = await CommentAnalyzer(FakeLlm(pieces=(json_text(payload),))).analyze(SRC)

    assert got.aspects == [{'aspect': '物流', 'polarity': 'positive'}], got.aspects
    assert '玄学词' not in [a['aspect'] for a in got.aspects]


async def test_bad_sentiment_is_a_failure_not_neutral():
    payload = dict(GOOD, sentiment='比较满意')
    with pytest.raises(AnalysisUnavailable) as e:
        await CommentAnalyzer(FakeLlm(pieces=(json_text(payload),))).analyze(SRC)
    assert 'bad-sentiment' in str(e.value)


async def test_quality_accepts_quoted_int_but_not_text():
    ok = dict(GOOD, quality='5')
    got = await CommentAnalyzer(FakeLlm(pieces=(json_text(ok),))).analyze(SRC)
    assert got.quality == 5

    bad = dict(GOOD, quality='很高')
    with pytest.raises(AnalysisUnavailable) as e:
        await CommentAnalyzer(FakeLlm(pieces=(json_text(bad),))).analyze(SRC)
    assert 'bad-quality' in str(e.value)


async def test_json_inside_fence_or_prose_is_still_parsed():
    wrapped = '好的，分析如下：\n```json\n' + json_text(GOOD) + '\n```\n就这些。'
    got = await CommentAnalyzer(FakeLlm(pieces=(wrapped,))).analyze(SRC)
    assert got.analyzed and got.sentiment == 'positive'


async def test_no_json_is_a_failure():
    with pytest.raises(AnalysisUnavailable) as e:
        await CommentAnalyzer(FakeLlm(pieces=('这条评价挺好的，没什么可说的。',))).analyze(SRC)
    assert 'no-json' in str(e.value)


async def test_empty_content_costs_no_generation():
    """空正文 ⇒ 不花一次生成（与 insight 的「证据不足不编」同形）。阳性对照见 happy path 的 calls==1。"""
    llm = FakeLlm(pieces=(json_text(GOOD),))
    got = await CommentAnalyzer(llm).analyze('   ')

    assert (got.analyzed, got.reason, llm.calls) == (False, 'empty-content', [])


async def test_rate_limit_and_timeout_converge_to_unavailable():
    resp = httpx.Response(429, request=httpx.Request('POST', 'http://llm.invalid/v1/chat/completions'))
    with pytest.raises(AnalysisUnavailable) as e:
        await CommentAnalyzer(FakeLlm(raises=RateLimitError('x', response=resp, body=None))).analyze(SRC)
    assert 'RateLimitError' in str(e.value)

    with pytest.raises(AnalysisUnavailable) as e2:
        await CommentAnalyzer(FakeLlm(delay=0.5), timeout_seconds=0.05).analyze(SRC)
    assert 'timeout' in str(e2.value)


async def test_empty_generation_is_a_failure():
    with pytest.raises(AnalysisUnavailable) as e:
        await CommentAnalyzer(FakeLlm(pieces=('',))).analyze(SRC)
    assert 'empty-generation' in str(e.value)


def test_parse_only_accepts_whitelisted_aspects_and_parses_plain_json():
    out = parse_analysis(json_text(GOOD), SRC)
    assert out.analyzed and all(a['aspect'] in ASPECTS for a in out.aspects)


# ===== 端点档 =====


async def post_analysis(app, *, token, payload):
    headers = {'content-type': 'application/json'}
    if token is not None:
        headers['X-Mall-Internal-Token'] = token
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://ai.invalid') as c:
        r = await c.post('/analysis/comment', headers=headers, json=payload)
        return r.status_code, dict(r.headers), (r.json().get('data') or {})


BODY = {'commentId': 7, 'productId': 27, 'productName': '小米8', 'content': SRC, 'star': 5}


async def test_missing_internal_token_is_401(build_app):
    """⛔ C 端不该驱动花费：分析口只要内部凭据。"""
    status, _, _ = await post_analysis(build_app(), token=None, payload=BODY)
    assert status == 401


async def test_analysis_happy_path_returns_structured_payload(build_app, monkeypatch):
    app = build_app()
    install_llm(monkeypatch, pieces=(json_text(GOOD),))
    status, headers, data = await post_analysis(app, token='pytest-internal-token', payload=BODY)

    assert (status, data['analyzed'], data['sentiment'], data['quality']) == (200, True, 'positive', 4)
    assert data['model'] == 'pytest-model', '回写 ai_model 要用它'
    assert headers.get('x-ai-fallback') is None


async def test_model_failure_degrades_without_writing_anything(build_app):
    app = build_app(pieces=('\u8fd9\u6761\u8bc4\u4ef7\u633a\u597d\u7684\uff0c\u6ca1\u4ec0\u4e48\u53ef\u8bf4\u7684\u3002',))
    status, headers, data = await post_analysis(app, token='pytest-internal-token', payload=BODY)
    assert status == 200 and data['analyzed'] is False and data['reason'] == 'model-no-json'
    assert headers.get('x-ai-fallback') == 'true'
