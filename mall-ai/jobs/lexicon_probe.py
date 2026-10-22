"""离线测量脚本：算出归一层别名表（`normalize.py` 里的 `lexicon`）带来多少收益、代价是多少。

这份文件不参与运行期装配。配置层规定别名表只从 Nacos 读，不在代码里硬编码，
所以这里产出的是数据和一份候选表提案；是否写进 Nacos 由业务方决定。

三个指标各有各的分母，不能混在一起引用：

1. `mergeRate`（收益）：同一意图、不同措辞的变体族里，全部成员落进同一个 `cache_key` 的族占比。
   族的构造方式是：拿标注查询集，把句子里出现的同义词逐条换成该组的其它成员，
   词表来自 `jobs/corpus_gen.py` 的 `ALIASES`，所以"本来就该归并"这件事不依赖人工判断。
2. `literalRetention` 与 `canonicalLeak`（不变量，对应 `service.py` 里检索式的构造规则）：
   BM25 检索式 = `normalized.text + normalized.recalled`。
   - `literalRetention`：用户实际写的那个词面仍然留在检索式里的比例，期望为 1.0000；
   - `canonicalLeak`：规范词出现在检索式里的比例，期望为 0.0000（反例是把 `T恤` 换成 `服装` 去搜）。
   这两项是归并率的护栏：只看归并率会把"用规范词顶掉用户原词"也当成优化。
3. `overMerge`（代价）：把查询集按 `cache_key` 分组，同组内两条查询的标注集完全不相交就算误并。
   缓存依赖"同一个键必然同一个意图"这个前提，误并的直接后果是把 A 查询的结果发给 B 查询。
   `noanswer` 那批查询标注集为空，集合相似度没有定义，单独计入 `skippedNoGold`，不进入上面任何一项。

档位（`sources`，同一份查询集逐档跑，档位之间唯一的变量是别名表）：
  - `empty`   = `lexicon={}`，也就是配置缺省状态
  - `prod`    = Nacos 里的现值（见 `PROD_LEXICON` 的取法，7 条）
  - `prodPlusCampaign` = 现值并上由 `corpus_gen.ALIASES` 派生的候选表（纸面提案）

用法：`cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/lexicon_probe.py [--limit N]`

`bench/out/` 是被 gitignore 的产物目录，`queries.json` 可能被清掉，这时脚本会直接报缺文件。
重新生成：`./.venv/Scripts/python.exe jobs/corpus_gen.py --products 10000 --queries 1000 --seed 20261009 --out bench/out`。
参数必须是 `--queries 1000` 而不是 999：999 那一档去重后只剩 998 条（`exact` 少一条），
和基线用的不是同一批查询。生成后 `manifest.json` 要与既有那份逐字节相同、`corpus.jsonl` 的 sha256
要与建索引时使用的那份相同；不一致说明参数抄错了，这次算出的指标不能和基线对比。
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

# 下面这份别名表是从 Nacos 只读抄回的现值（不是代码内置的默认表）：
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

# 类目词表 = dev 库 `pms_product_category` 里能从根走到的全部 name
#   取法：`select id,name,parent_id,level from pms_product_category`
#   （`app/main.py` 的 `_load_categories` 把 portal `/product/categoryTreeList` 的结果展平，就是这一集合；
#    id 12 的分类已删除，挂在它下面的 13/14 从根走不到，所以不在这份清单里。）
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
    """由同义词表派生的候选别名表，只是提案，不会被写进配置。

    形状是 `{别名: 规范词}`，与 Nacos 里那把键的格式一致；规范词本身不进表（它就是匹配后的归属）。
    """
    out: dict[str, str] = {}
    for canonical, aliases in ALIASES.items():
        for alias in aliases:
            if alias != canonical:
                out[alias] = canonical
    out.update(PROD_LEXICON)                      # 现值一条不丢：提案是在现值上补全，不是替换
    return out


def _fold(text: str) -> str:
    """与 `normalize._width_fold` 相同的折叠规则，用于在查询文本里定位词面。"""
    return unicodedata.normalize("NFKC", text).lower()


def build_families(cases: list[dict], limit: int | None) -> list[dict]:
    """构造同义变体族：一条查询里出现了某个同义组的成员，就把该组全部写法各替换一遍。

    每族的 `word` 是句子里实际命中的那个词面，`variants` 是该组全部成员写法（包含原词面自己）。
    """
    groups = {canonical: (canonical, *aliases) for canonical, aliases in ALIASES.items()}
    families: list[dict] = []
    for case in cases[:limit] if limit else cases:
        folded_text = _fold(case["text"])
        for canonical, members in groups.items():
            hits = [m for m in members if _fold(m) in folded_text]
            if not hits:
                continue
            word = max(hits, key=len)             # 最长的成员才是句子里真正出现的那个词面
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
    """复刻生产代码里 BM25 检索式的构造：残余词加上被抽走的字面词，不含规范词。"""
    return " ".join(x for x in [nq.text, *nq.recalled] if x) or nq.raw


def measure(cases: list[dict], lexicon: dict[str, str]) -> dict:
    """对一档别名表算出三项指标；同一份 `cases`，档位之间唯一的变量是 `lexicon`。"""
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
            # 字面保有：用户在这条变体里写的那个词面（组内成员）必须还在检索式里
            written = [m for m in group_members if m in _fold(variant)]
            if written:
                total_lit += 1
                retained += any(w in st for w in written)
            # 规范词外泄：只检查残余检索词那一截（`nq.text`），不检查整条检索式。
            #   原因在于字面词本身可能包含规范词：例如 '短袖t恤' 是用户自己写的词面，
            #   进入 `recalled` 是正确的，而规范词 'T恤' 恰好是它的子串，
            #   拿整条检索式做包含判断会把它误读成"外泄"。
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
    """反证档位：故意把检索式改成"用规范词顶替字面词"，看指标是否真的读得出来。

    这时 `literalRetention` 必须明显下降；如果它不掉，说明这项指标不管实现怎么写都不会变，
    真的改坏了也发现不了。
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
    """查询集缺失时直接退出，并把重新生成的命令写清楚。"""
    path = BENCH / "queries.json"
    if not path.exists():
        raise SystemExit(f"缺 {path} —— 先跑："
                         "jobs/corpus_gen.py --products 10000 --queries 1000 --seed 20261009 --out bench/out"
                         "（然后核对 manifest.json 与 corpus.jsonl 与灌索引那批相同）")
    return path


def explain(cases: list[dict], lexicon: dict[str, str], n: int) -> dict:
    """`--explain` 用的定位数据：把没归并上的族和归并错了的组逐条列出来，方便在输出里查。"""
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
