"""评价智能分析（A5）：把一条评价文本交给模型，产出**结构化且有界**的结论。

🔴 三条口径，每条都有机器可验的形状（`tests/test_comment_analysis.py`）：

1. **不编**（本项目的通用红线，在这里落到可检验的形式）：
   - `keywords` 里每一项都必须在**原文里逐字出现**，否则丢弃；
   - `aspect` 必须落在**白名单**里（聚合表按 aspect 分组，自由抽取会把聚合面撑爆）；
   - `sentiment` / `quality` 必须是规定取值面内的值。
2. **解析不出合规结构就当失败**（`Analyzed=False` + reason），⛔ 不许拿默认值/中性值去顶 —— 那等于把"没分析成"写成"分析结果是中性"。
3. **一次调用**（单发 token 上限 + 一次等待上限），失败/超时/429 都收敛成"未分析"，由调用方决定不写回写。

⛔ 这里**不做**商品维度的 pros/cons 聚合（那是 A5 的第二片：按 aspect 汇总 `pms_comment_ai_aspect`）。
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass, field
from typing import Any

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

#: aspect 白名单（**代定待业务复核**）：聚合表 `pms_comment_ai_aspect` 按它分组，
#: 所以必须是有限集合 —— 让模型自由造词，聚合面第二天就成垃圾场。
ASPECTS: tuple[str, ...] = ('物流', '质量', '外观', '价格', '服务', '性能', '续航', '屏幕', '包装', '性价比')

SENTIMENTS: tuple[str, ...] = ('positive', 'neutral', 'negative')
POLARITIES: tuple[str, ...] = ('positive', 'negative')
# 批257 · 可疑判定面（W5，`plan/04` §8 第 10 行）。🔴 与 `ASPECTS` 同一条理由：**必须是有限集合** ——
# 这一列会被后台按值筛（`ai_suspicion='template-repeat'` 拉一屏出来看），让模型自由造词等于把筛选面
# 变成垃圾场。取值面刻意是「可疑的**形状**」而不是"这条是不是刷单"：后者是要人定的结论，
# 前者是模型真能从文本里看见的东西。⛔ 不许在这里发明"置信度"那类它给不出来的东西。
SUSPICIONS: tuple[str, ...] = ('normal', 'no-content', 'template-repeat', 'mismatch', 'ad', 'abuse')
#: `None` 与 `'normal'` 是两件事：前者 = 这一项没判定（**不许**读成"正常"），后者 = 模型明确说正常。
#: 口径与那六列的 `NULL = 未分析` 同源（`document/sql/upgrade-t54.sql:23-28` 的注释就是这么写的）。

MAX_KEYWORDS = 5
MAX_ASPECTS = 6
MAX_CONTENT_CHARS = 500          # 与 C 端 textarea 同一个上界；超了截断（prompt 预算是我们出的）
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
    """模型这一侧不可用（429/超时/网络/非 JSON/不合规）。调用方据此**不写回**。"""


@dataclass(frozen=True)
class Analysis:
    analyzed: bool
    sentiment: str = NEUTRAL_HINT
    quality: int | None = None
    aspects: list[dict[str, str]] = field(default_factory=list)
    keywords: list[str] = field(default_factory=list)
    reason: str | None = None
    # 批257：可疑面。🔴 缺省是 `None`（= 这一项没判定）而**不是** `'normal'` ——
    # 把"没给"落成"正常"就是替数据编结论，与"解析不出 ≠ 中性"是同一条红线的两半（判据钉它）。
    suspicion: str | None = None


class CommentAnalyzer:
    # 🔴 默认 1200 不是拍的：真读一片（2026-09-29）一次分析用了 **completion 521 / total 750** ——
    #    结构化 JSON 比一句洞察长得多，800 只剩 279 的余量，稍长的评价就会撞上限 ⇒ **静默回空 content** ⇒ 判降级。
    #    ⚠️ 它是**上限**不是花销（只对真生成的 token 计费），调大只是把「静默回空」换成「分析得完整一点」。
    # 🔴 单发上限 **4000**（一手读数逼出来的，别再往下调）：直接量原始流 —— 这个 prompt 让思考型模型
    #    推理 **3626~3807 字（≈2000 tokens）**，而 JSON 答案只要 ~200 字。上限 2000 时 `content=0` 且
    #    `completion_tokens` 恰好撞满上限（推理吃光预算 ⇒ 静默回空）；4000 才留得下答案余量。
    #    ⚠️ 它是**上限**不是花销，但 A5 的**单条成本由推理主导**（每次约 2200 tokens 里九成是推理）。
    # 🔴 等待上限 45s：4000 上限下实测约 16~25s，给足余量。
    #    这是后台作业、不是用户面前的请求，等久一点比丢掉分析划算；外层的 Java 读超时（35s）更大 ⇒ 内层先决断。
    def __init__(self, llm: object, *, max_tokens: int = 4000, timeout_seconds: float = 45.0) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def analyze(self, content: str, product_name: str = '') -> Analysis:
        text = content.strip()[:MAX_CONTENT_CHARS]
        if not text:
            # 空正文 ⇒ 没什么可分析，也不该花一次生成（与 insight 的"证据不足不编"同形）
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
        except BudgetExceeded:                  # 🔴 钱闸是**策略停**（本次运行到此为止），⛔ 不许被折叠成「模型不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权都收敛成"模型不可用"
            raise AnalysisUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise AnalysisUnavailable('empty-generation')
        return parse_analysis(raw, text)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("comment_analysis", self._llm)   # M7 成本分账
        return ''.join(pieces)


def parse_analysis(raw: str, source_text: str) -> Analysis:
    """把模型输出**严格**解析成合规结构；任何不合规都抛 `AnalysisUnavailable`（"没分析成" ≠ "中性"）。

    `source_text` 是判「不编」的依据：keywords 必须能在它里面逐字找到。
    """
    payload = _extract_json(raw)
    sentiment = str(payload.get('sentiment') or '').strip().lower()
    if sentiment not in SENTIMENTS:
        raise AnalysisUnavailable(f'bad-sentiment:{sentiment[:16]}')

    quality_raw = payload.get('quality')
    if not isinstance(quality_raw, int) or isinstance(quality_raw, bool):
        # 字符串 "4" 也考虑一下（模型偶尔加引号）——那不算编造，只是引号，允许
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
        # 🔴 不编：正文里没有这个词就丢掉（模型很爱"总结"出一个漂亮但原文没有的词）
        if text and text in source_text and text not in keywords and len(keywords) < MAX_KEYWORDS:
            keywords.append(text)

    # 批257：suspicion 走**宽容但可见**那一档，与 sentiment/quality 的"不合规就整条判失败"刻意不同。
    # 两条理由：① 这一列是新增面，老 prompt 出来的模型不会带它 —— 让它把已有的分析整条打死是回归；
    # ② 但⛔ 绝不因为"没带"就写 `normal`：没判定 = NULL，写进库就是替这条评价编了一个结论。
    raw_suspicion = str(payload.get('suspicion') or '').strip().lower()
    suspicion = raw_suspicion if raw_suspicion in SUSPICIONS else None

    return Analysis(analyzed=True, sentiment=sentiment, quality=quality, aspects=aspects,
                    keywords=keywords, suspicion=suspicion)


def _extract_json(raw: str) -> dict[str, Any]:
    """模型有时会包 ```json ``` 或加一句话 ⇒ 抠出第一个平衡的大括号对象；抠不出就抛。

    批186：扫描收进 `app.json_extract`（**认字符串字面量** —— 正文里落单的 `{`/`}` 不再带偏计数）。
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
