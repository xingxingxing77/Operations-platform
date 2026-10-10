"""意图分层的**第二档**：词面 TF-IDF 近邻（零网络、零 LLM、纯 Python；只在规则表未命中时才跑）。

为什么要有第二档（一手读数 = `jobs/intent_coverage.py` 打在 `evals/intent_set.json` 上）：
  `cs.RULES` 是**固定词面的子串匹配**，用户换一个说法就落空 ⇒ 落到 `CHITCHAT/default`，
  而 `default` 在 A3/A4 那条链上是"让模型凭常识聊一句"，不是"我不知道"。
  规则表加词能治标，但词表会越长越互相抢（`order-refund` 与 `policy-after-sale` 为「退款」让位、
  `product-buy` 的「买」把「买的东西还没收到」抢去当导购，都是同一件事的两面）⇒ 分层：
  **第一档 = 规则（命中即回、零花费、可解释），第二档 = 近邻（只在 miss 时兜一把）**。

三条口径（改动前请先读完，破了就是事故）：
  1. ⛔ **这里不是第二处意图判定**（判据⑥：全仓只允许 `cs.classify` 一处决策）。本模块只出
     **候选排序 + 相似度 + 重合数**，「算不算数、低于多少就放弃、放弃回哪儿」全部留在 `classify` 里。
     所以这里刻意**不 import `cs`**（意图名用字面量键，`tests/test_intent_nn.py` 钉住它与 `cs.INTENT_*` 对齐），
     ⛔ 也不在这里出现 `default` / `CHITCHAT` 这种出口。
  2. **词面特征，⛔ 不是模型向量**：特征是「连续中文片段的 2-gram」+「ASCII 词」，权重是 TF-IDF。
     复用 `faq_tools.cjk_bigrams` 那一条规则（⛔ 不抄第二份 bigram），这样第二档与检索侧的证据门槛
     共享同一个词面粒度；代价是对**同义但不同字**的说法（"寄"vs"发"）没有泛化 —— 那是嵌入档的活，
     本战役按 §7.1 的零花费拍板不带进来。
  3. **兜不住就回 `default`**（与加这档之前逐字相同），⛔ 不新增第三种出口。
"""

from __future__ import annotations

import math
import re
from collections import Counter, defaultdict

from app.tools.faq_tools import cjk_bigrams

# 规则表之外的说法也认得到的锚点。**刻意不收类目/品牌词**（"T恤""耐克"这类填充词一旦进锚点，
# 评测集里同类目的问法就靠填充词而非句式相似匹配 ⇒ 读数虚高）；
# 也⛔不放闲聊锚点：这一档只负责"兜到四个可执行意图之一"，兜不到就交回 `default`。
ANCHORS: dict[str, tuple[str, ...]] = {
    "ORDER_INQUIRY": (
        "我下的单子现在什么状态",
        "单子派出去了没有",
        "货品现在走到哪一步了",
        "快递三天了没有动静",
        "包裹一直没收到",
        "什么时候才能送到我手上",
        "付了钱东西还没见着",
        "我这次下的单能催一下吗",
        "那笔单子迟迟不见寄出",
        "物流信息一直没有更新",
        "我等的货今天能不能到",
        "钱付了货没影",
        "退回去的钱几号能到我卡里",
        "我那笔钱什么时候处理完",
        "钱到账户了没有",
        "上的单子签收了我没拿到",
    ),
    "POLICY": (
        "下单之后一般几天寄出",
        "收到之后不合适能否退回",
        "来回寄回来的费用谁来承担",
        "无凭证能否申请换一件",
        "保障期能有多长",
        "是不是给开增值税的凭证",
        "不免费寄的那种怎么收费",
        "不满七天的退换怎么算",
        "这个平台对售后是怎么说明的",
        "东西有毛病要怎么处理",
        "说明书上没写清楚的操作",
        "领用之前要满足哪些前提",
        "免费寄送的额度是多少",
        "这类服务是怎么规定的",
        "买之前想先弄清平台怎么说",
        "凭证丢了还能补吗",
    ),
    "PRODUCT": (
        "求一款适合日常用的",
        "有啥可以选择的",
        "给我点挑选的思路",
        "想挑一个趁手的东西",
        "有没有别的可以挑",
        "哪种更加适合冬天",
        "想要那种轻薄的手感",
        "价位合适一点的有哪些",
        "帮我拿个主意选哪个",
        "有什么值得入手的",
        "适合送人的那种",
        "找个能跑步用的",
        "这个价位上还有别的吗",
        "想要名声响一点的那个",
        "给推荐点思路就好",
        "选它还是选另一个",
    ),
    "MARKETING": (
        "给会员出一版券的方案",
        "策划一次促单的动作",
        "运营这边需要一版玩法",
        "帮我配一批满减给会员",
        "大促那几天怎么拉人",
        "写一版推广的打法",
        "给这次的活动定个套路",
        "想要一份发券的思路",
    ),
}

_ASCII_RE = re.compile(r"[a-z0-9]+")
_N = sum(len(v) for v in ANCHORS.values())
_IDF_MAX = math.log((_N + 1) / 1) + 1.0


def _features(text: str) -> list[str]:
    """词面特征 = 中文 2-gram（复用 `cjk_bigrams`，⛔ 不写第二份）+ ASCII 小写词。"""
    feats = list(cjk_bigrams(text))
    feats.extend(_ASCII_RE.findall((text or "").lower()))
    return feats


def _build() -> tuple[dict[str, list[tuple[int, float]]], list[float], list[str], dict[str, float]]:
    """离线建倒排：词 → [(锚点下标, 权重)]，外加每条锚点的 L2 模、意图名与全表 idf。"""
    flat: list[tuple[str, list[str]]] = [
        (intent, _features(text)) for intent, texts in ANCHORS.items() for text in texts
    ]
    df: Counter[str] = Counter()
    for _, feats in flat:
        df.update(set(feats))
    idf = {f: math.log((_N + 1) / (d + 1)) + 1.0 for f, d in df.items()}
    postings: dict[str, list[tuple[int, float]]] = defaultdict(list)
    norms: list[float] = []
    intents: list[str] = []
    for idx, (intent, feats) in enumerate(flat):
        intents.append(intent)
        weights = {f: idf[f] for f in set(feats)}
        norms.append(math.sqrt(sum(w * w for w in weights.values())) or 1.0)
        for f, w in weights.items():
            postings[f].append((idx, w))
    return dict(postings), norms, intents, idf


_POSTINGS, _NORMS, _INTENTS, _IDF = _build()


def score(text: str) -> tuple[tuple[str, float, int], ...]:
    """按意图聚合的近邻候选 `(intent, 余弦, 重合特征数)`，余弦降序（每个意图只留最好那条锚点）。

    ⛔ 这里不做任何"够不够格"的判断 —— 阈值与回落属于决策，判据⑥ 要求它只在 `classify` 里。
    第三栏「重合了几个词面特征」只随读数带出（排障用：0.20 档下它的最小值本来就是 ≥2，
    所以生产闸门没用它，`cs.NN_MIN_*` 那两条注释记的是这个现证）。
    """
    feats = set(_features(text))
    if not feats:
        return ()
    qnorm_sq = 0.0
    acc: dict[int, float] = defaultdict(float)
    ov: Counter[int] = Counter()
    for f in feats:
        w = _IDF.get(f, _IDF_MAX)          # 表外词按 df=0 取最大 idf（它只抬高查询模、不参与点积）
        qnorm_sq += w * w
        for idx, aw in _POSTINGS.get(f, ()):
            acc[idx] += w * aw
            ov[idx] += 1
    if qnorm_sq <= 0.0:
        return ()
    qnorm = math.sqrt(qnorm_sq)
    best: dict[str, tuple[float, int]] = {}
    for idx, dot in acc.items():
        cos = dot / (qnorm * _NORMS[idx])
        cur = best.get(_INTENTS[idx])
        if cur is None or cos > cur[0]:
            best[_INTENTS[idx]] = (cos, ov[idx])
    return tuple(sorted(((i, round(c, 6), o) for i, (c, o) in best.items()), key=lambda x: -x[1]))
