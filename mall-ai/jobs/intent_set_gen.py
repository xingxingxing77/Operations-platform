"""意图问法集生成器 —— AI/RAG 战役 Wave A / A1 的**量具**（`plan/04` §7.3）。

为什么要有它（一手口径，不是推断）：意图分类器现在只有一张**固定词面**的规则表
（`app/agents/cs.py` 的 `RULES`），而它的评测底账是 `evals/golden_set.json` 的 **28 条人工 case**
⇒ "规则表覆盖了多少真实问法"这件事**从来没有过读数**，只有印象。要分层（规则 fast-path + 近邻兜底）
就得先有一张够大的问法集，否则前后对比是噪声（§6.5② 拍板 B 原话：语料不到 ≥300 条测出来的是噪声）。

三条口径：
  1. **构造即标注 + 全序确定**：一条 case 的期望意图来自**模板属于哪个意图族**（写在哪个族下就是哪个），
     ⛔ 不是事后人标的；展开顺序 = 模板序 × 类目序 × 填充序，不用随机数排序 ⇒ 同一份代码两次生成逐字节相同
     （`--seed` 只影响价格族的取值，同样可复现）。判据里第一条就是"重跑一遍字节相同"。
  2. **三档（`tier`）是这张集的设计核心**：
     - `keyword` = 句子里**带**规则词，且 fast-path 给的意图**正确**（应当命中）；
     - `free` = 句子**不带**任何规则词（fast-path 必落空 ⇒ 这一档就是"规则表的盲区"，也是第二层唯一能改进的档）；
     - `misroute` = 带规则词但 fast-path 给的意图**是错的**（例：「买的{cat}什么时候能到手」含「买」⇒ 落 PRODUCT，
       而用户问的是订单）。这一档是 fast-path 的**结构性代价**，第二层碰不到它（只在整表落空时才跑）⇒ 故意留着，
       ⛔ 不许为了让"命中率"好看把它删掉。
     生成器**自己验这三条**：`free` 档逐条对照从 `RULES` 现取的词表（⛔ 不抄第二份），出现任何一个规则词就当场红；
     `keyword`/`misroute` 档则拿 `classify(layered=False)` 现判，档位与实测不符就红。
  3. 词表复用 `jobs/corpus_gen.py` 的 `LEAVES`（32 个真叶子类目 + 属性/场景/品牌），⛔ 不另编一套类目词。

用法：
    python jobs/intent_set_gen.py --out evals/intent_set.json
    python jobs/intent_set_gen.py --check-only          # 不落盘，只跑自检并打计数
"""

from __future__ import annotations

import argparse
import json
import random
import sys
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.agents.cs import (  # noqa: E402  意图常量与规则表 = 这张集的定义来源（单一真值）
    INTENT_CHITCHAT,
    INTENT_MARKETING,
    INTENT_ORDER,
    INTENT_POLICY,
    INTENT_PRODUCT,
    RULES,
    classify,
)
from jobs.corpus_gen import LEAVES  # noqa: E402

KEYWORD_TIER = "keyword"
FREE_TIER = "free"
MISROUTE_TIER = "misroute"
HOLDOUT_TIER = "holdout"      # 手写的同集外问法：阈值是在模板族上扫出来的，这一档专治"在自家考卷上调参"

#: 全仓就这五个意图 ⇒ 期望值不许写出第六种。
VALID_INTENTS = frozenset({INTENT_ORDER, INTENT_POLICY, INTENT_PRODUCT, INTENT_MARKETING, INTENT_CHITCHAT})

MIN_TOTAL = 2000

#: 规则词表从 `RULES` 现取（⛔ 不抄第二份）—— `free` 档"不许出现任何一个"就拿这张表判。
RULE_WORDS = tuple(sorted({kw for rule in RULES for kw in rule.keywords}))

# --------------------------------------------------------------------------------------
# 模板族：`(family, intent, template, kind)`。kind 决定填充口径；模板只能用 {cat} 与该 kind 提供的槽位。
# `free` 族的每一句都不许带规则词（自检会逐条查，带了就红 —— 那才是这张集诚实的地方）。
# --------------------------------------------------------------------------------------
PRODUCT_FREE = (
    ("prod-free-attr", "求一款{attr}的{cat}", "attr"),
    ("prod-free-attr-pair", "想要{attr}又{attr2}的那种{cat}", "attr_pair"),
    ("prod-free-attr-good", "{cat}里{attr}的算不算好用", "attr"),
    ("prod-free-attr-find", "手头就想找个{attr}的{cat}", "attr"),
    ("prod-free-attr-who", "{attr}这一路的{cat}哪家做得好", "attr"),
    ("prod-free-scene-choose", "{scene}用的{cat}，有啥选择", "scene"),
    ("prod-free-scene-hand", "{scene}的时候哪种{cat}称手", "scene"),
    ("prod-free-scene-match", "平时{scene}，配个什么样的{cat}", "scene"),
    ("prod-free-scene-occasion", "{scene}场合拿得出手的{cat}有几种", "scene"),
    ("prod-free-brand-pair", "{cat}挑{brand}还是{brand2}", "brand_pair"),
    ("prod-free-brand-rest", "{cat}除了{brand}还有别的门路吗", "brand"),
    ("prod-free-price", "手头{price}元，能拿下什么{cat}", "price"),
    ("prod-free-price-attr", "不到{price}元的{cat}能做到{attr}吗", "price_attr"),
    ("prod-free-opinion", "给点意见，{cat}该选哪一种", "none"),
    ("prod-free-where", "{attr}的{cat}，哪里能找到", "attr"),
    ("prod-free-thought", "求{cat}的思路，别太夸张的那种", "none"),
)

POLICY_FREE = (
    ("policy-free-days", "下单之后一般几天寄出", "none"),
    ("policy-free-return", "收到之后不合适，能否寄回", "none"),
    ("policy-free-freight", "来回寄回来的费用谁来承担", "none"),
    ("policy-free-invoice", "是不是给开增值税的凭证", "none"),
    ("policy-free-warranty", "{cat}的保障期能有多长", "none"),
    ("policy-free-seven", "不满七天的{cat}能否换一件", "none"),
    ("policy-free-said", "平台对{cat}这一类是怎么说明的", "none"),
    ("policy-free-defect", "{cat}有毛病要走哪道手续", "none"),
    ("policy-free-usage", "{attr}这种功能那一下该怎么按", "attr"),
    ("policy-free-manual", "{cat}的随附说明在哪里能翻到", "none"),
    ("policy-free-threshold", "到什么额度才免寄件费", "none"),
    ("policy-free-money-back", "钱退回到卡里一般走几天", "none"),
)

ORDER_FREE = (
    ("order-free-status", "我下的单子现在是什么状态", "none"),
    ("order-free-sent", "单子派出去了没有", "none"),
    ("order-free-move", "{cat}现在走到哪一步了", "none"),
    ("order-free-shadow", "付了钱{cat}还没见着影", "none"),
    ("order-free-quiet", "{cat}那条物流一直没动静", "none"),
    ("order-free-today", "今天之内能把{cat}送过来吗", "none"),
    ("order-free-signed", "显示签收了可我手里没有{cat}", "none"),
    ("order-free-hurry", "上的那笔单子能催一催吗", "none"),
    ("order-free-arrive", "退回去的那笔钱几号到我卡上", "none"),
    ("order-free-wait", "等了三天{cat}还是没音讯", "none"),
)

MARKETING_FREE = (
    ("mkt-free-coupon", "给会员出一版券的方案", "none"),
    ("mkt-free-play", "运营这边需要一版玩法", "none"),
    ("mkt-free-promo", "策划一次促单的动作", "none"),
    ("mkt-free-big", "大促那几天怎么把人拉回来", "none"),
    ("mkt-free-cat", "{cat}这一档怎么招呼客人", "none"),
    ("mkt-free-idea", "想要一份发下去的优惠思路", "none"),
)

CHITCHAT_FREE = (
    "今天天气不错啊",
    "讲个笑话听听",
    "你是谁开发的",
    "谢谢啦",
    "辛苦了",
    "随便聊聊",
    "嗯嗯知道了",
    "好的收到",
    "这个{cat}真好看啊",
    "{brand}我听说过",
    "{attr}这个说法有意思吗",
    "我心情不太好",
    "明天又要上班了",
    "你会唱歌吗",
    "附近有什么好玩的地方",
)

# 🔴 `holdout` 档 = **手写的、不在任何模板表里**的问法（选型扫描只喂 `free` 档 ⇒ 这一档是同集之外的对照）。
# 为什么需要它：`NN_MIN_SCORE` 是在生成集上扫出来的（in-sample），只报那一档的 precision 会骗人；
# 这一档一个模板都没用过，它掉下来的 precision 才是"这层到底能不能出仓"的那个数。
HOLDOUT_CASES = (
    ("holdout-order-1", INTENT_ORDER, "在你们这儿下的那笔，什么时候能够到手"),
    ("holdout-order-2", INTENT_ORDER, "钱已经划过去了，货还没瞧见"),
    ("holdout-order-3", INTENT_ORDER, "快递那边还停在揽收，是不是没走"),
    ("holdout-order-4", INTENT_ORDER, "我惦记的那件东西目前进展如何"),
    ("holdout-order-5", INTENT_ORDER, "先前那一笔的进度麻烦给看看"),
    ("holdout-order-6", INTENT_ORDER, "昨天结的账，今天东西还在路上吗"),
    ("holdout-order-7", INTENT_ORDER, "退回的那笔款子落到账上没有"),
    ("holdout-order-8", INTENT_ORDER, "单子下了两天，还没看见动"),
    ("holdout-policy-1", INTENT_POLICY, "你们对破损件是怎么个说法"),
    ("holdout-policy-2", INTENT_POLICY, "尺寸不合适的话，能不能麻烦换一件"),
    ("holdout-policy-3", INTENT_POLICY, "寄回去产生的那部分开支归谁"),
    ("holdout-policy-4", INTENT_POLICY, "开一张增值税的票好办吗"),
    ("holdout-policy-5", INTENT_POLICY, "七天之外还能不能反悔"),
    ("holdout-policy-6", INTENT_POLICY, "这件东西的期限从签收算还是从下单算"),
    ("holdout-policy-7", INTENT_POLICY, "说明书丢掉一份，还有别的地方能查吗"),
    ("holdout-policy-8", INTENT_POLICY, "东西有磕碰，走哪一道才认"),
    ("holdout-product-1", INTENT_PRODUCT, "最近想添置点东西，你那边有什么门道"),
    ("holdout-product-2", INTENT_PRODUCT, "给老人挑一样日常用的，讲讲思路"),
    ("holdout-product-3", INTENT_PRODUCT, "兜里就三百块，够得上哪种"),
    ("holdout-product-4", INTENT_PRODUCT, "跑步的时候脚下垫的那种，有几种流派"),
    ("holdout-product-5", INTENT_PRODUCT, "上班背的那个东西，什么样子比较稳妥"),
    ("holdout-product-6", INTENT_PRODUCT, "想给家里换个气派点的摆件，有何高见"),
    ("holdout-product-7", INTENT_PRODUCT, "夏天贴身穿的，什么料子更舒服"),
    ("holdout-product-8", INTENT_PRODUCT, "小孩写字用的那张桌子，哪种趁手"),
    ("holdout-marketing-1", INTENT_MARKETING, "双十一那波，帮我想个拉新的套路"),
    ("holdout-marketing-2", INTENT_MARKETING, "会员这边能不能整点优惠的玩法"),
    ("holdout-marketing-3", INTENT_MARKETING, "把库存里那批处理掉，有什么招"),
    ("holdout-marketing-4", INTENT_MARKETING, "给新客的一重礼，怎么设合适"),
    ("holdout-chitchat-1", INTENT_CHITCHAT, "你在不在啊"),
    ("holdout-chitchat-2", INTENT_CHITCHAT, "刚刚网络卡了一下"),
    ("holdout-chitchat-3", INTENT_CHITCHAT, "行了就这样吧"),
    ("holdout-chitchat-4", INTENT_CHITCHAT, "今天加班到十点"),
    ("holdout-chitchat-5", INTENT_CHITCHAT, "换个话题吧"),
    ("holdout-chitchat-6", INTENT_CHITCHAT, "算了不弄了"),
)

# `(family, intent, template)`：带规则词且 fast-path **给对**意图的族（第二层不许改变它们的归属）。
KEYWORD_CASES = (
    ("kw-order-self", INTENT_ORDER, "帮我查订单，{cat}那一笔"),
    ("kw-order-where", INTENT_ORDER, "{cat}物流到哪了"),
    ("kw-order-prev", INTENT_ORDER, "上一单买的{cat}什么情况"),
    ("kw-policy-return", INTENT_POLICY, "{cat}支持退货吗"),
    ("kw-policy-ship", INTENT_POLICY, "下单后多久发货，{cat}"),
    ("kw-policy-invoice", INTENT_POLICY, "{cat}能开发票吗"),
    ("kw-policy-rule", INTENT_POLICY, "{cat}的售后规则是什么"),
    ("kw-product-buy", INTENT_PRODUCT, "想买一件{cat}"),
    ("kw-product-which", INTENT_PRODUCT, "{cat}推荐哪款"),
    ("kw-product-cost", INTENT_PRODUCT, "{cat}多少钱"),
    ("kw-product-cheaper", INTENT_PRODUCT, "有点贵的{cat}，有便宜点的吗"),
    ("kw-product-have", INTENT_PRODUCT, "有没有值得看的{cat}介绍"),
    ("kw-marketing-plan", INTENT_MARKETING, "帮我做个{cat}的发券方案"),
)

# 带规则词但 fast-path **给错**意图的族 —— 结构性代价，故意留在集里当反向读数。
MISROUTE_CASES = (
    ("mis-order-buy", INTENT_ORDER, "买的{cat}什么时候能到手"),        # 「买」→ product-buy 先命中
    ("mis-order-paid", INTENT_ORDER, "买的那笔{cat}钱都付了"),          # 同上
    ("mis-policy-freight", INTENT_POLICY, "有没有关于寄件费的说明"),      # 「有没有」→ product-lookup
)


def _slot_lists(leaf) -> dict[str, list[str]]:
    return {
        "cat": [leaf.name],
        "attr": list(leaf.attrs),
        "scene": list(leaf.scenes),
        "brand": [b[0] for b in leaf.brands],
        "price": [str(int(leaf.price[0]))],
    }


def _combos(leaf, kind: str, rng: random.Random) -> list[dict[str, str]]:
    """把某一族的填充口径展开成具体的槽位字典。

    两条约束：① 成对族要求两个词不同（⛔ 不生成「挑耐克还是耐克」这种自相矛盾的句子）；
    ② 每族每类目**限量**（属性取前 3、场景取前 2、品牌取前 2）—— 不限的话 `PRODUCT` 一族会占掉
     全集七成，前后对比就变成"只看导购档"了。上限取的是**词表顺序的前几项**（确定性），⛔ 不是随机抽样。
    """
    s = _slot_lists(leaf)
    attrs, scenes, brands = s["attr"][:3], s["scene"][:2], s["brand"][:2]
    if kind == "none":
        return [{}]
    if kind == "attr":
        return [{"attr": a} for a in attrs]
    if kind == "scene":
        return [{"scene": v} for v in scenes]
    if kind == "brand":
        return [{"brand": b} for b in brands]
    if kind == "price":
        return [{"price": rng.choice(s["price"])}]
    if kind == "attr_pair":
        return [{"attr": a, "attr2": b} for a in attrs for b in s["attr"] if a != b][:6]
    if kind == "brand_pair":
        return [{"brand": a, "brand2": b} for a in brands for b in s["brand"] if a != b][:4]
    if kind == "price_attr":
        return [{"price": rng.choice(s["price"]), "attr": a} for a in attrs]
    raise AssertionError(f"未知的填充口径：{kind}")


def rule_words_in(text: str) -> list[str]:
    """文本里出现的规则词（用来判一条 case 到底属于哪一档 —— ⛔ 与 `classify` 同一张词表）。"""
    return [kw for kw in RULE_WORDS if kw in text]


def gen_cases(seed: int) -> tuple[list[dict], int]:
    rng = random.Random(seed)
    cases: list[dict] = []
    seen: set[str] = set()
    dup = 0

    def push(family: str, intent: str, tier: str, text: str) -> None:
        nonlocal dup
        if text in seen:      # 同一句话数两遍 = 切片被重复句 dominate ⇒ 去重，且把去重量报出来
            dup += 1
            return
        seen.add(text)
        cases.append({"id": f"{family}#{len(cases):05d}", "text": text, "expect": intent,
                      "tier": tier, "family": family})

    free_groups = (
        (PRODUCT_FREE, INTENT_PRODUCT),
        (POLICY_FREE, INTENT_POLICY),
        (ORDER_FREE, INTENT_ORDER),
        (MARKETING_FREE, INTENT_MARKETING),
    )
    for families, intent in free_groups:
        for family, tpl, kind in families:
            if kind == "none" and "{cat}" not in tpl:
                # 不带槽位的句子**一条就是一条**：跟着 32 个类目跑 32 遍 = 同一句话被数 32 次
                # （本文件第一版实测到的缺陷，⛔ 不是假想）。
                push(family, intent, FREE_TIER, tpl)
                continue
            for leaf in LEAVES:
                for combo in _combos(leaf, kind, rng):
                    push(family, intent, FREE_TIER, tpl.format(cat=leaf.name, **combo))

    for tpl in CHITCHAT_FREE:
        if "{" not in tpl:
            push("chitchat-free", INTENT_CHITCHAT, FREE_TIER, tpl)
            continue
        for i, leaf in enumerate(LEAVES):
            s = _slot_lists(leaf)
            combo = {"cat": s["cat"][0]}
            if "{brand}" in tpl:
                combo["brand"] = s["brand"][i % len(s["brand"])]
            if "{attr}" in tpl:
                combo["attr"] = s["attr"][i % len(s["attr"])]
            push("chitchat-free", INTENT_CHITCHAT, FREE_TIER, tpl.format(**combo))

    for family, intent, text in HOLDOUT_CASES:
        push(family, intent, HOLDOUT_TIER, text)

    for family, intent, tpl in KEYWORD_CASES:
        for leaf in LEAVES:
            push(family, intent, KEYWORD_TIER, tpl.format(cat=leaf.name))

    for family, intent, tpl in MISROUTE_CASES:
        for leaf in LEAVES:
            push(family, intent, MISROUTE_TIER, tpl.format(cat=leaf.name))

    return cases, dup


def self_check(cases: list[dict]) -> dict:
    """三档的定义**由实测反查**（不是靠模板写法自证）：档位与 `classify(layered=False)` 的结果不符就红。"""
    free_with_rule_word, keyword_not_hit, keyword_wrong, misroute_not_wrong, bad_intent = [], [], [], [], []
    for case in cases:
        text, tier, expect = case["text"], case["tier"], case["expect"]
        if expect not in VALID_INTENTS:
            bad_intent.append(case["id"])
        words = rule_words_in(text)
        intent, rule = classify(text, layered=False)
        if tier == FREE_TIER and words:
            free_with_rule_word.append((case["id"], words[:3]))
        elif tier == KEYWORD_TIER:
            if rule == "default":
                keyword_not_hit.append(case["id"])
            elif intent != expect:
                keyword_wrong.append((case["id"], intent, expect))
        elif tier == MISROUTE_TIER:
            if rule == "default" or intent == expect:
                misroute_not_wrong.append((case["id"], intent, rule, expect))
    if bad_intent:
        raise AssertionError(f"出现了第五种意图之外的期望值：{bad_intent[:5]}")
    if free_with_rule_word:
        raise AssertionError(f"`free` 档里出现了规则词（档位定义破了）：{free_with_rule_word[:8]}")
    if keyword_not_hit:
        raise AssertionError(f"`keyword` 档却落空了（fast-path 判据不成立）：{keyword_not_hit[:8]}")
    if keyword_wrong:
        raise AssertionError(f"`keyword` 档命中的意图与期望不符（应归 misroute）：{keyword_wrong[:8]}")
    if misroute_not_wrong:
        raise AssertionError(f"`misroute` 档其实没走错（这一族已不成立，要么删要么改档）：{misroute_not_wrong[:8]}")

    counts: dict[str, int] = {}
    for case in cases:
        counts[f"{case['tier']}:{case['expect']}"] = counts.get(f"{case['tier']}:{case['expect']}", 0) + 1
    return counts


def build_document(cases: list[dict], seed: int, dup_dropped: int) -> dict:
    counts = self_check(cases)
    ids = [c["id"] for c in cases]
    if len(ids) != len(set(ids)):
        raise AssertionError("id 出现重复，条目无法点名")
    texts = [c["text"] for c in cases]
    if len(texts) != len(set(texts)):
        raise AssertionError(f"问法重复（{(len(texts) - len(set(texts)))} 条）：同句数两遍会歪曲切片")
    if len(cases) < MIN_TOTAL:
        raise AssertionError(f"问法集只 {len(cases)} 条，低于 {MIN_TOTAL} 的判据下限")
    return {
        "version": 1,
        "generatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "seed": seed,
        "dedupDropped": dup_dropped,
        "note": (
            "意图分类分层的评测底账（AI/RAG 战役 Wave A / A1，`plan/04` §7.3）。"
            "三档 tier：free = 不含任何规则词（fast-path 必落空，第二层唯一能改进的档）；"
            "keyword = 含规则词且 fast-path 给对（第二层不许动）；"
            "misroute = 含规则词但 fast-path 给错意图（结构性代价，第二层碰不到，⛔ 不许为读数好看删档）。"
            "档位不是自述：生成器拿 `classify(layered=False)` 反查过每一条（口径见 `jobs/intent_set_gen.py` 文档）。"
            "⛔ 这里不放要花模型钱的东西 —— 那一半归 nightly LLM-as-Judge。"
        ),
        "counts": counts,
        "cases": cases,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", default="evals/intent_set.json")
    parser.add_argument("--seed", type=int, default=20261010)
    parser.add_argument("--check-only", action="store_true", help="只跑自检与计数，不落盘")
    args = parser.parse_args(argv)

    cases, dup = gen_cases(args.seed)
    doc = build_document(cases, args.seed, dup)
    print(f"cases={len(cases)} seed={args.seed} dedupDropped={dup}")
    for key in sorted(doc["counts"]):
        print(f"  {key:34s} {doc['counts'][key]}")
    if args.check_only:
        print("--check-only：未落盘")
        return 0
    out = Path(args.out)
    out.write_text(json.dumps(doc, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print(f"写入 {out}（{out.stat().st_size} bytes）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
