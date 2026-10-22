"""查询归一层：热路径只做规则化归一，不调用 LLM。
LLM 改写（`rewrite_query()`）仅在长对话轮里按需触发，不在这条热路径上。
归一结果同时是缓存键的来源——缓存键必须基于归一后的 query（`sha1(归一后文本)`），
而非原始 query，否则同一意图的不同措辞无法命中同一缓存项。

边界（当前已知的局限）：
- 价格表达式只识别带方向的写法（以内/以下/以上/≤/≥/不超过/至少/区间）与"预算 X"；"500 左右"不解析。
- 中文数字只解规范写法（`三百`、`一千二百`、`5百`、`2万`）；口语省略式 `一千二` 会解成 1002。
- 类目词表（`categories`）与别名表（`lexicon`）在同一趟最长匹配中处理，复合词会被拆成"类目 + 残余修饰词"。
- 单字语气词只在词块首尾剥离，且两字及以下的词块不剥——"目的"不会被削成"目"；
  代价是词中的"的"永远保留（"便宜的耳机"原样进 key），整块都是语气词时才丢弃。
"""

from __future__ import annotations

import hashlib
import re
import unicodedata
from dataclasses import dataclass

_CN_DIGITS = {'零': 0, '一': 1, '二': 2, '两': 2, '三': 3, '四': 4,
              '五': 5, '六': 6, '七': 7, '八': 8, '九': 9}
_CN_UNITS = {'十': 10, '百': 100, '千': 1000}
# 数字：阿拉伯数字、中文数字及混写（如 5百、2万）
# 两个字符类都必须含 `\d`，否则 `5百` 会被切成「5」和「百」两段、解成 100 而不是 500
_NUM = r'(?:\d+(?:\.\d+)?|[0-9零一二两三四五六七八九十百千万]+)'

_PRICE_PATTERNS: tuple[tuple[str, str], ...] = (
    # (方向, 正则)  方向 ∈ max / min / range
    ('range', rf'(?P<lo>{_NUM})\s*元?\s*[-~到至]\s*(?P<hi>{_NUM})\s*元?'),
    ('max', rf'(?:不超过|不高于|低于|少于|最多)\s*(?P<n>{_NUM})\s*元?'),
    ('max', rf'(?P<n>{_NUM})\s*元?\s*(?:以内|以下|之内)'),
    ('max', rf'[≤<]=?\s*(?P<n>{_NUM})\s*元?'),
    ('min', rf'(?:不低于|至少|高于|超过)\s*(?P<n>{_NUM})\s*元?'),
    ('min', rf'(?P<n>{_NUM})\s*元?\s*(?:以上|往上)'),
    ('min', rf'[≥>]=?\s*(?P<n>{_NUM})\s*元?'),
    ('max', rf'(?:预算|价位|控制在)\s*(?P<n>{_NUM})\s*元?'),
)

# 多字停用短语：礼貌语、量词、虚指，命中即整段删除
STOP_PHRASES = ('我想要', '我想', '我要', '帮我', '给我', '推荐', '有没有', '请问', '麻烦',
                '来一', '一副', '一个', '一台', '一款', '那些', '什么样子', '怎么样')
# 单字语气词，只在词块首尾剥离
_EDGE_PARTICLES = '的了吗呢啊呀吧哈哦嘛'


def cjk_to_int(text: str) -> float | None:
    """将中文数字或混写形式转为整数：`三百`->300、`一千二百`->1200、`5百`->500、`2万`->20000、`500`->500；无法解析时返回 None。"""
    s = text.strip()
    if not s:
        return None
    if re.fullmatch(r'\d+(?:\.\d+)?', s):
        return float(s)
    if '万' in s:
        head, _, tail = s.partition('万')
        hv = _section(head) if head else 1
        tv = _section(tail) if tail else 0
        return None if hv is None else hv * 10000 + (tv or 0)
    return _section(s)


def _section(s: str) -> float | None:
    """解析万以下一段数字：`三百二十五`、`十`、`5百` 等。"""
    total = 0.0
    digit: float | None = None
    for ch in s:
        if ch.isdigit():
            digit = float(ch)
        elif ch in _CN_DIGITS:
            digit = float(_CN_DIGITS[ch])
        elif ch in _CN_UNITS:
            total += (1.0 if digit is None else digit) * _CN_UNITS[ch]
            digit = None
        else:
            return None
    if digit is not None:
        total += digit
    return total


@dataclass(frozen=True)
class NormalizedQuery:
    text: str                      # 剥离价格/类目/停用词后的残余检索词
    price_min: float | None = None
    price_max: float | None = None
    categories: tuple[str, ...] = ()
    # 被别名或类目表匹配到的原始词面（折叠后形式）。它们参与 BM25 检索式，但不参与缓存键——
    # 参与键的是 `categories`（规范词），否则"智能手机"与"移动电话"会因词面不同而打不中同一缓存项。
    recalled: tuple[str, ...] = ()
    raw: str = ''                  # 仅供日志输出，不参与缓存键计算

    def canonical(self) -> str:
        return '|'.join((
            self.text,
            ','.join(self.categories),
            '' if self.price_min is None else repr(self.price_min),
            '' if self.price_max is None else repr(self.price_max),
        ))

    def cache_key(self) -> str:
        # 基于归一后的文本，而非原始 query
        return hashlib.sha1(self.canonical().encode('utf-8')).hexdigest()


def _width_fold(text: str) -> str:
    """全角转半角、大小写归一（NFKC 会将"５００"折为"500"、全角标点折为半角）。"""
    return unicodedata.normalize('NFKC', text).lower()


def normalize_query(raw: str, lexicon: dict[str, str] | None = None,
                  categories: list[str] | tuple[str, ...] | None = None) -> NormalizedQuery:
    text = _width_fold(raw or '')
    price_min: float | None = None
    price_max: float | None = None

    for direction, pattern in _PRICE_PATTERNS:
        match = re.search(pattern, text)
        if not match:
            continue
        if direction == 'range':
            lo, hi = cjk_to_int(match.group('lo')), cjk_to_int(match.group('hi'))
            if lo is None or hi is None:
                continue
            price_min = lo if price_min is None else min(price_min, lo)
            price_max = hi if price_max is None else max(price_max, hi)
        else:
            value = cjk_to_int(match.group('n'))
            if value is None:
                continue
            if direction == 'max':
                price_max = value if price_max is None else min(price_max, value)
            else:
                price_min = value if price_min is None else max(price_min, value)
        text = (text[:match.start()] + ' ' + text[match.end():])

    # 词表 = 别名表与类目名，在同一趟最长匹配中处理。例如"蓝牙耳机"在没有该别名时，
    # 会因类目"耳机"是它的子串而被拆成"类目=耳机 + 残余词=蓝牙"。
    found: list[str] = []
    # 词表必须先经过同一个折叠函数再比对：`text` 已经 NFKC + 小写，而类目名是原样（如 `T恤`、`iPad 配件`），
    # 不折叠就永远匹配不上，导致词表拆分静默失效。
    # 键 = 折叠后的匹配串，值 = 要回显给下游的规范词（原样）。
    folded: dict[str, str] = {}
    for term in set(lexicon or ()) | set(categories or ()):
        if term:
            folded.setdefault(_width_fold(term), (lexicon or {}).get(term, term))
    surface: list[str] = []
    # 长度相同时必须有确定的次级排序键：`folded` 的插入顺序来自 `set(lexicon) | set(categories)`，
    # 而字符串集合的迭代顺序随 PYTHONHASHSEED 变化。若只按长度排（`key=len, reverse=True` 是稳定排序，
    # 平局保持插入顺序），则同长度的两个重叠词面谁先吃掉公共部分会随进程变化，
    # 导致缓存键与 BM25 检索式同时随重启漂移。
    # 解决：次级键用字典序（`(-len(k), k)`），使排序结果与 PYTHONHASHSEED 无关。
    for f in sorted(folded, key=lambda k: (-len(k), k)):
        if f in text:
            text = text.replace(f, ' ')
            canonical = folded[f]
            if canonical not in found:
                found.append(canonical)
            if f not in surface:
                surface.append(f)        # 字面词进 BM25，规范词进缓存键：两件事分开
    categories = found

    for phrase in STOP_PHRASES:
        if phrase in text:
            text = text.replace(phrase, ' ')

    blocks = []
    for block in re.split(r'[\s,，。!！?？、;；:：]+', text):
        if block and all(ch in _EDGE_PARTICLES for ch in block):
            continue                                    # 整块都是语气词时丢弃
        if len(block) > 2:
            block = block.strip(_EDGE_PARTICLES)         # 两字词不剥离，防止"目的"变成"目"
        if block:
            blocks.append(block)

    return NormalizedQuery(text=' '.join(sorted(blocks)),
                           price_min=price_min, price_max=price_max,
                           categories=tuple(sorted(categories)),
                           recalled=tuple(sorted(surface)), raw=raw)
