"""归一层别名表（`normalize.py` 的 `lexicon`）的**两格读数**量具 —— AI/RAG 战役 Wave A / A3。

⛔ 这份文件不参与运行期装配：`app/config.py:351` 写死了「别名表只从 Nacos 读、不许在代码里硬编码一张表」，
   所以这里产的是**读数 + 纸面候选表**，落不落在 Nacos 归用户/业务拍。

三栏口径（分母各不相同，⛔ 混引就是耍赖 —— 与 `jobs/evidence_gate_probe.py` 同纪律）：

  1. `mergeRate`（收益）：同一意图、不同措辞的**变体族**里，全部成员落进同一个 `cache_key` 的族占比。
     族 = 拿战役那 999 条标注查询，把句子里出现的同义词逐条换成该组的其它成员（构造即同义，
     词表 = `jobs/corpus_gen.py:159` 的 `ALIASES`），所以"应当归并"这件事不依赖任何人工判断。
  2. `literalRetention` / `canonicalLeak`（不变量，`service.py:121-124` 那条）：
     BM25 检索式 = `normalized.text + normalized.recalled`。
     · `literalRetention` = 用户**实际写的那个词面**还留在检索式里的比例（要 = 1.0000）；
     · `canonicalLeak`   = **规范词**漏进检索式的比例（要 = 0.0000，反例 = 把 `T恤` 换成 `服装` 去搜）。
     这两栏是"归并率"的**代价侧护栏**：光看归并率会把"用规范词顶掉字面词"当成优化。
  3. `overMerge`（代价）：把 999 条按 `cache_key` 分组，同组内**两条查询的标注集完全不相交**即为误并
     —— 缓存服务的是"同键必同意图"这个前提，误并的直接后果是把 A 查询的结果发给 B 查询。
     `noanswer` 那 111 条标注集为空 ⇒ Jaccard 无定义，单独记 `skippedNoGold`，⛔ 不算进任何一栏。

档位（`sources`，同一份查询集逐档跑）：
  · `empty`   = `lexicon={}`（配置缺省，也是战役简报里"近乎空表"那一档）
  · `prod`    = **Nacos 现值**（2026-10-10 11:0x 只读 GET `dataId=mall-ai-dev.yaml` 抄回，7 条）
  · `prodPlusCampaign` = 现值 ∪ 由 `corpus_gen.ALIASES` 派生的候选表（纸面提案）

用法：`cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/lexicon_probe.py [--limit N]`

⚠️ `bench/out/` 是 gitignore 的产物目录，`queries.json` 会被清掉（本批就是这么撞上的）。重生成 =
    `./.venv/Scripts/python.exe jobs/corpus_gen.py --products 10000 --queries 1000 --seed 20261009 --out bench/out`
    —— 注意是 **`--queries 1000` 而不是 999**：999 那一档去重后只剩 998 条（`exact` 少一条），
    与基线那份不是同一批查询。重生成后 `manifest.json` 必须与既有那份**逐字节相同**、
    `corpus.jsonl` 的 sha256 必须与灌索引那批用的那份相同（批262 现证过这条不变式；
    不一致就说明参数抄错了，⛔ 那份读数不可与基线对读）。
"""

from __future__ import annotations

import argparse
import json
import sys
import unicodedata
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.normalize import normalize_query  # noqa: E402
from jobs.corpus_gen import ALIASES  # noqa: E402

BENCH = Path(__file__).resolve().parent.parent / "bench" / "out"

# 🔴 Nacos 现值（2026-10-10 11:0x 一手读数，非代码内置表）：
#   curl -s "localhost:8848/nacos/v1/cs/configs?dataId=mall-ai-dev.yaml&group=DEFAULT_GROUP"
PROD_LEXICON: dict[str, str] = {
    "智能手机": "手机通讯",
    "移动电话": "手机通讯",
    "手机": "手机通讯",
    "笔记本电脑": "笔记本",
    "平板": "平板电脑",
    "短袖T恤": "T恤",
    "短袖": "T恤",
}

# 类目词表现值 = 云机 dev 库 `pms_product_category` 里**能从根走到的**全部 name
#   （取法：`.qoder-tmp/cloud-sql.ps1 -Sql "select id,name,parent_id,level from pms_product_category"`；
#    `app/main.py:109` 的 `_load_categories` 把 portal `/product/categoryTreeList` 展平，就是这个集合。
#    id 12 那行已删 ⇒ 挂在它下面的 13/14 走不到，不在表里。）
PROD_CATEGORIES: tuple[str, ...] = (
    "服装", "手机数码", "家用电器", "家具家装", "汽车用品", "电脑办公",
    "外套", "T恤", "休闲裤", "牛仔裤", "衬衫",
    "手机通讯", "男鞋", "手机配件", "摄影摄像", "影音娱乐", "数码配件", "智能设备",
    "电视", "空调", "洗衣机", "冰箱", "厨卫大电", "厨房小电", "生活电器", "个护健康",
    "厨房卫浴", "灯饰照明", "五金工具", "卧室家具", "客厅家具",
    "全新整车", "车载电器", "维修保养", "汽车装饰",
    "平板电脑", "笔记本", "硬盘",
)


def candidate_lexicon() -> dict[str, str]:
    """由战役同义表派生的候选别名表（纸面提案，⛔ 不落主干）。

    形状 = `{别名: 规范词}`，与 Nacos 那把键的口径一致。规范词本身不进表（它就是匹配后的归属）。
    """
    out: dict[str, str] = {}
    for canonical, aliases in ALIASES.items():
        for alias in aliases:
            if alias != canonical:
                out[alias] = canonical
    out.update(PROD_LEXICON)                      # 现值一条不丢：提案是"补全"不是"替换"
    return out


def _fold(text: str) -> str:
    """与 `normalize._width_fold` 同口径的折叠，用来在查询文本里定位词面。"""
    return unicodedata.normalize("NFKC", text).lower()


def build_families(cases: list[dict], limit: int | None) -> list[dict]:
    """构造"同义变体族"：同一条查询里出现某个同义组的成员，就逐词替换出该组的全部写法。

    每族的 `word` = 句子里**实际命中的那个词面**，`variants` = 该组全部成员写法（含原词面自己）。
    """
    groups = {canonical: (canonical, *aliases) for canonical, aliases in ALIASES.items()}
    families: list[dict] = []
    for case in cases[:limit] if limit else cases:
        folded_text = _fold(case["text"])
        for canonical, members in groups.items():
            hits = [m for m in members if _fold(m) in folded_text]
            if not hits:
                continue
            word = max(hits, key=len)             # 最长的那个成员才是句子里真正出现的面
            variants: list[str] = []
            for m in members:
                variants.append(case["text"].replace(word, m, 1))
            uniq = list(dict.fromkeys(variants))
            if len(uniq) > 1:
                families.append({"id": case["id"], "type": case["type"], "group": canonical,
                             "text": case["text"], "word": word, "variants": uniq,
                             "relevant": {k: v for k, v in case["relevant"].items() if v > 0}})
    return families


def search_text_of(nq) -> str:
    """复刻 `service.py:124` 那行：残余词 + 被抽走的**字面**词，⛔ 不是规范词。"""
    return " ".join(x for x in [nq.text, *nq.recalled] if x) or nq.raw


def measure(cases: list[dict], lexicon: dict[str, str]) -> dict:
    """一档词表的三栏读数。同一份 `cases`，档位之间唯一变量就是 `lexicon`。"""
    fams = build_families(cases, None)
    merged = 0
    retained = total_lit = 0
    leaked = total_canon = 0
    for fam in fams:
        keys = {normalize_query(v, lexicon, PROD_CATEGORIES).cache_key() for v in fam["variants"]}
        merged += len(keys) == 1
        group_members = {_fold(m) for m in ( fam["group"], *ALIASES[fam["group"]] )}
        for variant in fam["variants"]:
            nq = normalize_query(variant, lexicon, PROD_CATEGORIES)
            st = _fold(search_text_of(nq))
            # 字面保有：用户这条变体里写的那个词面（组内成员）必须还在检索式里
            written = [m for m in group_members if m in _fold(variant)]
            if written:
                total_lit += 1
                retained += any(w in st for w in written)
            # 规范词外泄：只看**残余检索词**那一截（`nq.text`），⛔ 不看整条检索式。
            #    量具自身踩过一次假阳性：'短袖t恤' 是用户自己写的字面词（进 `recalled` 是对的），
            #    而规范词 'T恤' 恰好是它的子串 ⇒ 拿整条检索式做 `in` 判断会把它读成"外泄"。
            if nq.categories:
                total_canon += 1
                leaked += any(_fold(c) in _fold(nq.text) for c in nq.categories)

    by_key: dict[str, list[dict]] = defaultdict(list)
    for case in cases:
        by_key[normalize_query(case["text"], lexicon, PROD_CATEGORIES).cache_key()].append(case)
    over = 0
    dup_groups = 0
    skipped_no_gold = 0
    for group in by_key.values():
        if len(group) < 2:
            continue
        dup_groups += 1
        golds = [set(g["relevant"]) for g in group]
        if not any(golds):
            skipped_no_gold += sum(len(g) for g in golds if not g)
        for i in range(len(golds)):
            for j in range(i + 1, len(golds)):
                if golds[i] and golds[j] and not (golds[i] & golds[j]):
                    over += 1
                    break
            else:
                continue
            break

    return {
        "lexiconSize": len(lexicon),
        "families": len(fams),
        "mergeRate": round(merged / len(fams), 4) if fams else None,
        "literalRetention": round(retained / total_lit, 4) if total_lit else None,
        "literalChecked": total_lit,
        "canonicalLeak": round(leaked / total_canon, 4) if total_canon else None,
        "canonicalChecked": total_canon,
        "dupKeyGroups": dup_groups,
        "overMergeGroups": over,
        "overMergeRate": round(over / dup_groups, 4) if dup_groups else None,
        "skippedNoGold": skipped_no_gold,
    }


def counterfactual(cases: list[dict], lexicon: dict[str, str]) -> dict:
    """不变量的**有牙档**：把检索式改成"规范词顶替字面词"（`service.py:123` 那条反例）。

    `literalRetention` 必须显著掉下来 —— 否则这一栏量的是个恒真数，改坏了也读不出。
    """
    retained = total = 0
    fams = build_families(cases, None)
    for fam in fams:
        group_members = {_fold(m) for m in (fam["group"], *ALIASES[fam["group"]])}
        for variant in fam["variants"]:
            nq = normalize_query(variant, lexicon, PROD_CATEGORIES)
            st = _fold(" ".join(x for x in [nq.text, *nq.categories] if x) or variant)
            written = [m for m in group_members if m in _fold(variant)]
            if written:
                total += 1
                retained += any(w in st for w in written)
    return {"literalRetention": round(retained / total, 4) if total else None,
            "literalChecked": total}


def _require_queries() -> Path:
    """产物缺失时把**重生成命令**当场说清楚（本批撞过一次：`bench/out` 被清，探针直接 FileNotFoundError）。"""
    path = BENCH / "queries.json"
    if not path.exists():
        raise SystemExit(f"缺 {path} —— 先跑："
                         "jobs/corpus_gen.py --products 10000 --queries 1000 --seed 20261009 --out bench/out"
                         "（然后核对 manifest.json 与 corpus.jsonl 与灌索引那批相同）")
    return path


def explain(cases: list[dict], lexicon: dict[str, str], n: int) -> dict:
    """定位档：`--explain` 把"没归并上的族"和"归并错了的组"逐条打出来，供日志引用。"""
    unmerged = []
    for fam in build_families(cases, None):
        keys = {v: normalize_query(v, lexicon, PROD_CATEGORIES).canonical() for v in fam["variants"]}
        if len(set(keys.values())) > 1:
            unmerged.append({"id": fam["id"], "group": fam["group"], "keys": keys})
    by_key: dict[str, list[dict]] = defaultdict(list)
    for case in cases:
        by_key[normalize_query(case["text"], lexicon, PROD_CATEGORIES).cache_key()].append(case)
    wrong = [{"key": k, "members": [{"id": c["id"], "text": c["text"],
                                      "gold": len(c["relevant"])} for c in g]}
             for k, g in by_key.items()
             if len(g) > 1 and any(set(g[i]["relevant"]) and not (set(g[i]["relevant"])
                                                                  & set(g[j]["relevant"]))
                                   for i in range(len(g)) for j in range(i + 1, len(g)))]
    return {"unmergedSample": unmerged[:n], "unmergedTotal": len(unmerged),
            "wrongMergeSample": wrong[:n], "wrongMergeTotal": len(wrong)}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="归一层别名表的两格读数")
    ap.add_argument("--limit", type=int, default=0, help="只取前 N 条查询（调试用，0 = 全量）")
    ap.add_argument("--explain", type=int, default=0, help="打印 N 条未归并族与误并组（定位用）")
    args = ap.parse_args(argv)

    cases = json.loads(_require_queries().read_text(encoding="utf-8"))["cases"]
    if args.limit:
        cases = cases[:args.limit]
    sources = {
        "empty": {},
        "prod": PROD_LEXICON,
        "prodPlusCampaign": candidate_lexicon(),
    }
    report = {"queryCount": len(cases),
              "candidateRows": len(candidate_lexicon()),
              "sources": {name: measure(cases, table) for name, table in sources.items()},
              "counterfactual": {name: counterfactual(cases, table)
                                 for name, table in sources.items()}}
    if args.explain:
        report["explain"] = {name: explain(cases, table, args.explain)
                             for name, table in sources.items() if name != "empty"}
    out = BENCH / "lexicon_probe.json"
    out.write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=1))
    print(f"\n[out] {out}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
