"""评价分析（comment_analysis）的测试：单元测试与端点测试两层。

最要紧的两条行为：
  - 不编造：`keywords` 必须能在原文里逐字找到、`aspect` 必须在白名单里；
  - 没分析成不等于中性：不合规/不可用一律抛 `AnalysisUnavailable`，不许拿默认值顶替。
"""

from __future__ import annotations

import asyncio
import json

import httpx
import pytest
from openai import RateLimitError

from app import main as app_main
from app.analysis.comment_analysis import (ASPECTS, SUSPICIONS, SYSTEM_PROMPT, AnalysisUnavailable,
                                            CommentAnalyzer, parse_analysis)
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
    """模型"总结"出原文没有的词时该词要被丢掉，这是"不编造"在评价分析里的可检验形式。"""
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
    """空正文不调用模型：`analyzed=False`、`reason='empty-content'`，且不产生任何 LLM 调用。
    有正文时确实调用一次（见 happy path 的 `calls == 1`）。"""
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
    """分析端点只接受带内部令牌的请求：C 端用户不应能驱动模型花费。"""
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

# ===== 可疑标记：取值范围有界 + 没判定不许读成正常 =====


def test_suspicion_in_whitelist_passes_through():
    got = parse_analysis(json_text({**GOOD, 'suspicion': 'template-repeat'}), SRC)
    assert got.suspicion == 'template-repeat'


def test_suspicion_outside_face_becomes_none_not_normal():
    """模型造出取值范围之外的值（比如它自己写 shua-dan）时，处理必须是"这一项没判定"
    （`suspicion is None`），不许回落到 `normal`——那等于替这条评价编一个结论；
    同时整条分析也不许因为这个新字段被判定失败。"""
    got = parse_analysis(json_text({**GOOD, 'suspicion': 'shua-dan'}), SRC)
    assert got.suspicion is None, '面外值回落 normal 就是编造'
    assert got.analyzed is True, '但整条分析不许因此打死（这一列是新增面，不是既有判据的前提）'


def test_missing_suspicion_is_none_while_analysis_still_succeeds():
    """回归护栏：不带 `suspicion` 字段的老形状照样分析成功，且 `suspicion` 是 None。"""
    got = parse_analysis(json_text(GOOD), SRC)
    assert got.analyzed is True and got.suspicion is None
    assert (got.sentiment, got.quality) == ('positive', 4), '既有三条判据不许因为我加一列而变'


def test_suspicion_is_case_and_space_normalized():
    got = parse_analysis(json_text({**GOOD, 'suspicion': '  No-Content '}), SRC)
    assert got.suspicion == 'no-content'


def test_prompt_lists_every_suspicion_value_and_forbids_the_conclusion():
    """取值范围必须完整写进 prompt 的约束行里（不写就等于让模型自由发挥）。
    断言刻意只钉"`suspicion 只能取这些值：` 这一行 + 紧跟其后的那一段"，不写成
    `value in SYSTEM_PROMPT` 那种散点断言：同一个值若在 prompt 多处出现，散点断言在
    约束行被删掉后仍然通过，测试就失效了——真相只能有一个来源。"""
    marker = 'suspicion 只能取这些值：'
    assert marker in SYSTEM_PROMPT, '约束行整行不见了，判据必须当场红'
    face = SYSTEM_PROMPT.split(marker, 1)[1].split('\n', 1)[0]
    for value in SUSPICIONS:
        assert value in face, '%s 不在约束行那一段里（实际那段：%s）' % (value, face[:120])
    assert '不要下「这是刷单」那种结论' in SYSTEM_PROMPT


async def test_endpoint_returns_suspicion_and_keeps_null_honest(build_app, monkeypatch):
    """端点两种情况都要覆盖：模型给了值要原样返回；没给值必须返回 null，不能回 'normal'。
    Java 侧 `CommentAiService` 直接拿这个字段写库，所以这里是那条 UPDATE 的上游。"""
    app = build_app()
    install_llm(monkeypatch, pieces=(json_text({**GOOD, 'suspicion': 'ad'}),))
    _, _, data = await post_analysis(app, token='pytest-internal-token', payload=BODY)
    assert data['suspicion'] == 'ad'

    app = build_app()
    install_llm(monkeypatch, pieces=(json_text(GOOD),))
    _, _, data = await post_analysis(app, token='pytest-internal-token', payload=BODY)
    assert data['suspicion'] is None, '没判定被写成 normal = 在库里替用户编结论'
