"""单条商品评价的结构化分析。

把一条评价文本交给模型，产出结构化且取值有界的结论（情感、质量分、维度、关键词、可疑标记）。

约束：
1. 不采信模型编造的内容：keywords 中的每个词必须在评价原文里逐字出现，否则丢弃；
   aspect 必须落在 ASPECTS 白名单内（聚合表 pms_comment_ai_aspect 按 aspect 分组，
   自由抽词会让分组维度失控）；sentiment / quality 必须是规定枚举内的值。
2. 解析不出合规结构就判失败（Analyzed=False 并给出 reason），不用默认值或中性值兜底——
   那等于把「没分析成」写成「分析结果是中性」。
3. 单次调用，有 token 上限与等待上限；失败/超时/429 统一收敛为「未分析」，由调用方决定不回写。

本模块不做商品维度的 pros/cons 聚合（那在 app/summary.py，按 aspect 汇总 pms_comment_ai_aspect）。
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass, field
from typing import Any

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

#: aspect 白名单（取值待业务复核）：聚合表 `pms_comment_ai_aspect` 按它分组，
#: 所以必须是有限集合——让模型自由造词，分组维度会迅速膨胀到不可用。
ASPECTS: tuple[str, ...] = ('物流', '质量', '外观', '价格', '服务', '性能', '续航', '屏幕', '包装', '性价比')

SENTIMENTS: tuple[str, ...] = ('positive', 'neutral', 'negative')
POLARITIES: tuple[str, ...] = ('positive', 'negative')
# 可疑标记的取值面。与 ASPECTS 同一条理由：必须是有限集合——这一列会被后台按值筛选
# （ai_suspicion='template-repeat' 拉出一屏待人工复核），让模型自由造词会让筛选失效。
# 取值刻意是「可疑的形状」而不是「这条是不是刷单」：后者要结合订单与账号数据由人来定，
# 前者才是模型能从评价文本本身看到的。不要在这里加置信度之类模型给不出的字段。
SUSPICIONS: tuple[str, ...] = ('normal', 'no-content', 'template-repeat', 'mismatch', 'ad', 'abuse')
#: None 与 'normal' 含义不同：前者 = 这一项没有判定（不能读成「正常」），后者 = 模型明确说正常。
#: 与数据库相应列「NULL = 未分析」的约定一致（见 document/sql/upgrade-t54.sql 中这些列的定义）。

MAX_KEYWORDS = 5
MAX_ASPECTS = 6
MAX_CONTENT_CHARS = 500          # 与 C 端输入框的字数上限一致；超长截断，prompt 预算由我方控制
NEUTRAL_HINT = '未分析'

SYSTEM_PROMPT = (
    "你是电商评价分析器。只依据 <user_data> 里的评价正文，输出一个 JSON 对象，字段如下：\n"
    '{"sentiment":"positive|neutral|negative","quality":1-5 的整数,'
    '"aspects":[{"aspect":"<下面列表里的一项>","polarity":"positive|negative"}],'
    '"keywords":["从正文里摘的词，最多 5 个"],'
    '"suspicion":"<下面可疑面里的一项>"}\n'
    f"aspect 只能取这些值：{'、'.join(ASPECTS)}。\n"
    f"suspicion 只能取这些值：{'、'.join(SUSPICIONS)}"
    "（normal=看不出可疑；no-content=凑字数/单字符/与商品无关；template-repeat=模板化重复措辞；"
    "mismatch=说的与商品对不上；ad=留了联系方式或导流；abuse=辱骂或违规）。"
    "🔴 只描述你**在正文里看到的形状**，⛔ 不要下「这是刷单」那种结论 —— 判刷单要用订单与账号数据，你没看到。\n"
    "⛔ keywords 必须是正文里**原样出现**的词，⛔ 不许造词、不许写正文里没有的依据；"
    "正文信息不足时 sentiment 取 neutral、aspects 与 keywords 给空数组。"
    "只输出 JSON，不要解释、不要 markdown 代码块。"
)


class AnalysisUnavailable(RuntimeError):
    """模型侧不可用（429/超时/网络/输出非 JSON/不合规）。调用方据此不回写结果。"""


@dataclass(frozen=True)
class Analysis:
    analyzed: bool
    sentiment: str = NEUTRAL_HINT
    quality: int | None = None
    aspects: list[dict[str, str]] = field(default_factory=list)
    keywords: list[str] = field(default_factory=list)
    reason: str | None = None
    # 可疑标记。缺省是 None（这一项没有判定）而不是 'normal'：
    # 把「没给出」写成「正常」等于替数据编造结论，与「解析失败 ≠ 中性」是同一条规则的两面。
    suspicion: str | None = None


class CommentAnalyzer:
    # max_tokens 默认 4000 来自实测：这个 prompt 会让思考型模型先产生大量推理内容
    # （实测推理约 2000 tokens，JSON 答案本身只要约 200 字）。上限设 800 或 2000 时，
    # 推理会吃光配额，表现为 content 静默回空、completion_tokens 恰好等于上限，被误判为降级；
    # 4000 才留得下答案的余量，不建议再调小。它是上限不是花销，只对真实生成的 token 计费，
    # 但单条成本确实由推理阶段主导。
    # timeout_seconds 默认 45 秒：4000 上限下实测约 16~25 秒，留足余量。
    # 这是后台作业而非用户面前的请求，等久一点比丢弃分析划算；
    # 外层 Java 调用方的读超时更长，由内层先得出结论。
    def __init__(self, llm: object, *, max_tokens: int = 4000, timeout_seconds: float = 45.0) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def analyze(self, content: str, product_name: str = '') -> Analysis:
        text = content.strip()[:MAX_CONTENT_CHARS]
        if not text:
            # 空正文没有可分析的内容，也不应消耗一次模型调用
            return Analysis(analyzed=False, reason='empty-content')
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": wrap_user_data(
                f"商品：{product_name}\n评价正文：{text}" if product_name else f"评价正文：{text}")},
        ]
        try:
            raw = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise AnalysisUnavailable('timeout') from e
        except BudgetExceeded:                  # 预算闸是策略性停止（本次运行到此为止），不能折叠成「模型不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权失败都收敛为「模型不可用」
            raise AnalysisUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise AnalysisUnavailable('empty-generation')
        return parse_analysis(raw, text)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("comment_analysis", self._llm)   # 按能力名 "comment_analysis" 记账成本
        return ''.join(pieces)


def parse_analysis(raw: str, source_text: str) -> Analysis:
    """把模型输出严格解析成合规结构；任何不合规都抛 AnalysisUnavailable。

    「没分析成」不等于「结果是中性」。source_text 是校验依据：keywords 必须能在其中逐字找到。
    """
    payload = _extract_json(raw)
    sentiment = str(payload.get('sentiment') or '').strip().lower()
    if sentiment not in SENTIMENTS:
        raise AnalysisUnavailable(f'bad-sentiment:{sentiment[:16]}')

    quality_raw = payload.get('quality')
    if not isinstance(quality_raw, int) or isinstance(quality_raw, bool):
        # 模型偶尔把数字加引号输出成字符串 "4"；接受这种写法，它只是格式问题，不算编造
        try:
            quality = int(str(quality_raw).strip())
        except (TypeError, ValueError):
            raise AnalysisUnavailable('bad-quality') from None
    else:
        quality = quality_raw
    quality = max(1, min(5, quality))

    aspects: list[dict[str, str]] = []
    for item in payload.get('aspects') or []:
        if not isinstance(item, dict):
            continue
        name = str(item.get('aspect') or '').strip()
        polarity = str(item.get('polarity') or '').strip().lower()
        if name in ASPECTS and polarity in POLARITIES and len(aspects) < MAX_ASPECTS:
            aspects.append({'aspect': name, 'polarity': polarity})

    keywords: list[str] = []
    for word in payload.get('keywords') or []:
        text = str(word).strip()
        # 不采信编造内容：正文里没有这个词就丢弃（模型倾向于总结出一个原文中不存在的漂亮词）
        if text and text in source_text and text not in keywords and len(keywords) < MAX_KEYWORDS:
            keywords.append(text)

    # suspicion 采用「宽容但不造假」的处理，与 sentiment/quality 的「不合规整条判失败」不同。
    # 两点理由：1. 这一列是新加的，旧版 prompt 的模型输出不会带它，若因此打死已有的分析会造成回归；
    # 2. 但缺失时绝不写成 normal：没有判定就是 None（落库为 NULL），写 normal 等于替这条评价编结论。
    raw_suspicion = str(payload.get('suspicion') or '').strip().lower()
    suspicion = raw_suspicion if raw_suspicion in SUSPICIONS else None

    return Analysis(analyzed=True, sentiment=sentiment, quality=quality, aspects=aspects,
                    keywords=keywords, suspicion=suspicion)


def _extract_json(raw: str) -> dict[str, Any]:
    """模型输出可能包着 ```json 代码块或多余说明文字，取第一个大括号平衡的 JSON 对象；取不到就抛异常。

    括号扫描实现在 app.json_extract 的 iter_candidates：它识别字符串字面量，
    正文里落单的 { 或 } 不会带偏计数。
    """
    candidate = next(iter_candidates(raw), None)
    if candidate is None:
        raise AnalysisUnavailable('unbalanced-json' if '{' in (raw or '') else 'no-json')
    try:
        payload = json.loads(candidate)
    except json.JSONDecodeError as e:
        raise AnalysisUnavailable(f'bad-json:{e.msg[:24]}') from e
    if not isinstance(payload, dict):
        raise AnalysisUnavailable('json-not-object')
    return payload
