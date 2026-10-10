"""词面证据闸（`has_evidence`）的**误杀率**量具 —— AI/RAG 战役 Wave A / A2。

🔴 为什么量的是"纯函数"而不是端到端 recall：
   `app/tools/faq_tools.py:44` 那道闸在**检索之后**（政策面 `search_policy`、导购面 `shopping_guide.py:133`
   都对返回命中逐条跑它）。所以闸的错有两种，且只有第一种能离线判：
     · **误杀**：检索把对题文档召回来了，闸说"无据" ⇒ 整条链路回答"没找到"。
     · **误放**：闸放过了离题命中。
   这一件量的是**「假如检索尽了力，闸还会不会杀掉正确答案」** —— 配对对象 = 标注里 gain>0 的那些文档。
   检索本身好不好是 `jobs/bench_eval.py` 那一档的事，两格不混。

数据源 = 战役的自建基准产物（`bench/out/`，`jobs/corpus_gen.py` 确定性生成）：
   `queries.json` 999 条构造即标注查询 × `corpus.jsonl` 一万条商品。
文档正文按**生产同一口径**拼：`FACES['product'].rerank_fields` = `name + sub_title + keywords`
（⛔ 不是把整行 JSON 拿去比对，字段面选错会让读数失真）。

读数口径（每档 + 总体都给两栏：`legacy` = 只有中文 bigram 的旧规则；`current` = 主干现在那份）：
   · `undecidable` 查询侧：`cjk_bigrams(query)` 为空的查询占比 —— 旧规则对它们**判不了**，
     判不了就返回 False ⇒ 这就是被误杀的那一批的形状来源。
   · `falseKill` 查询侧：**全部** gain>0 文档都被判无据的查询占比（= 端到端会答"没找到"）。
   · `falseKillDoc` 文档侧：被杀的 (查询, 对题文档) 对占比 —— 分母不同，别混着引。
   · `irrelevantPass` 代价侧：跨类目随机文档对被闸**放过**的占比（闸存在的理由就是拦住这批；
     加一档兜底必然把它推高，所以改后必须同栏复看，⛔ 不许只报误杀下降）。

改前那一趟里 `legacy` 与 `current` **必须逐栏相等** —— 那是这份量具自己的阳性对照。

用法：`PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/evidence_gate_probe.py [--sample 5] [--seed 20261010]`
"""

from __future__ import annotations

import argparse
import json
import random
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.service import FACES  # noqa: E402
from app.tools.faq_tools import cjk_bigrams, has_evidence  # noqa: E402

BENCH = Path(__file__).resolve().parent.parent / "bench" / "out"
TEXT_FIELDS = FACES["product"].rerank_fields   # ['name', 'sub_title', 'keywords'] —— 生产正文面
# ⚠️ 产物 `corpus.jsonl` 用的是驼峰（`subTitle`/`categoryName`），ES 文档字段才是下划线
#    （`jobs/bench_load.py:73` 写索时改名）⇒ 拿 `rerank_fields` 直接读产物会**静默少一段正文**，
#    第一版就是这么把 `irrPass` 读小了 0.0681→0.0286 的。映射表钉在这里，配一条判据。
ARTIFACT_KEY = {"name": "name", "sub_title": "subTitle", "keywords": "keywords",
                "category_name": "categoryName"}


def legacy_has_evidence(query: str, text: str) -> bool:
    """改前档（批263 之前、也是本批要对比的那一版）：**只有**中文 2-gram 相交。

    ⚠️ 这份复制是有意的：量具必须能同时报"旧规则"与"主干现状"，否则同一趟里读不出差别。
       判据 `test_legacy_column_matches_shipped_rule_before_change` 之外，改完主干后若有人把
       `has_evidence` 又改回纯 bigram，两栏会重新相等 ⇒ 变异判据会红。
    """
    return bool(cjk_bigrams(query) & cjk_bigrams(text))


def _doc_text(doc: dict) -> str:
    return " ".join(str(doc.get(ARTIFACT_KEY[f]) or "") for f in TEXT_FIELDS).strip()


def _load() -> tuple[list[dict], dict[str, dict], list[str]]:
    queries = json.loads((BENCH / "queries.json").read_text(encoding="utf-8"))["cases"]
    docs: dict[str, dict] = {}
    for line in (BENCH / "corpus.jsonl").read_text(encoding="utf-8").splitlines():
        if line.strip():
            d = json.loads(line)
            docs[str(d["id"])] = d
    live = [i for i, d in docs.items()
            if str(d.get("publish_status")) == "1" and str(d.get("delete_status")) == "0"]
    return queries, docs, live


def measure(gate, queries: list[dict], docs: dict[str, dict], live: list[str],
            sample: int, seed: int) -> dict:
    rng = random.Random(seed)
    by_slice: dict[str, dict] = {}
    overall = dict.fromkeys(("queries", "undecidable", "falseKill", "pairs", "pairsKilled",
                             "irrelevantPairs", "irrelevantPassed"), 0)

    def bucket(st: str) -> dict:
        b = by_slice.setdefault(st, dict.fromkeys(overall, 0))
        return b

    for q in queries:
        st = str(q.get("type"))
        b = bucket(st)
        text = str(q.get("text") or "")
        b["queries"] += 1
        if not cjk_bigrams(text):
            b["undecidable"] += 1
        relevant = [i for i, g in (q.get("relevant") or {}).items() if int(g) > 0 and i in docs]
        if relevant:
            kept = sum(1 for i in relevant if gate(text, _doc_text(docs[i])))
            b["pairs"] += len(relevant)
            b["pairsKilled"] += len(relevant) - kept
            if kept == 0:
                b["falseKill"] += 1
        # 代价侧：跨类目随机文档（闸要拦的就是这批）。归属类目取标注源文档，取不到就用任意一条
        src_cat = docs[relevant[0]].get(ARTIFACT_KEY["category_name"]) if relevant else None
        pool = [i for i in live if i not in set(relevant)
                and (src_cat is None or docs[i].get(ARTIFACT_KEY["category_name"]) != src_cat)]
        picks = rng.sample(pool, min(sample, len(pool))) if pool else []
        for i in picks:
            b["irrelevantPairs"] += 1
            if gate(text, _doc_text(docs[i])):
                b["irrelevantPassed"] += 1

    for st, b in by_slice.items():
        for k, v in b.items():
            overall[k] += v
    return {"slices": {st: _rates(b) for st, b in sorted(by_slice.items())},
            "overall": _rates(overall),
            "counts": {st: b for st, b in sorted(by_slice.items())},
            "overallCounts": overall}


def _rates(b: dict) -> dict:
    def ratio(num: str, den: str) -> float | None:
        d = int(b[den])
        return None if not d else round(int(b[num]) / d, 4)

    return {
        "queries": b["queries"],
        "undecidableRate": ratio("undecidable", "queries"),
        "falseKillRate": ratio("falseKill", "queries"),
        "falseKillDocRate": ratio("pairsKilled", "pairs"),
        "irrelevantPassRate": ratio("irrelevantPassed", "irrelevantPairs"),
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--sample", type=int, default=5, help="每条查询配对多少条跨类目干扰文档")
    ap.add_argument("--seed", type=int, default=20261010)
    ap.add_argument("--out", default=str(BENCH / "evidence_gate_probe.json"))
    args = ap.parse_args(argv)

    queries, docs, live = _load()
    report = {
        "note": "legacy = 只中文 bigram 的改前档；current = app.tools.faq_tools.has_evidence 主干现状",
        "params": {"sample": args.sample, "seed": args.seed, "textFields": TEXT_FIELDS,
                   "queries": len(queries), "corpus": len(docs), "liveCorpus": len(live)},
        "legacy": measure(legacy_has_evidence, queries, docs, live, args.sample, args.seed),
        "current": measure(has_evidence, queries, docs, live, args.sample, args.seed),
    }
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1) + "\n",
                              encoding="utf-8", newline="\n")

    for col in ("legacy", "current"):
        print(f"\n=== {col} ===")
        print(f"{'slice':<14}{'q':>5}{'undec':>8}{'falseKill':>11}{'docKill':>9}{'irrPass':>9}")
        sl = report[col]["slices"]
        for st in sorted(sl):
            r = sl[st]
            print(f"{st:<14}{r['queries']:>5}{_fmt(r['undecidableRate']):>8}{_fmt(r['falseKillRate']):>11}"
                  f"{_fmt(r['falseKillDocRate']):>9}{_fmt(r['irrelevantPassRate']):>9}")
        o = report[col]["overall"]
        print(f"{'OVERALL':<14}{o['queries']:>5}{_fmt(o['undecidableRate']):>8}{_fmt(o['falseKillRate']):>11}"
              f"{_fmt(o['falseKillDocRate']):>9}{_fmt(o['irrelevantPassRate']):>9}")
    same = report["legacy"] == report["current"]
    print(f"\nlegacy==current : {same}   （改前那趟必须 True = 量具自身的阳性对照）")
    print(f"written         : {args.out}")
    return 0


def _fmt(v) -> str:
    return "—" if v is None else f"{v:.4f}"


if __name__ == "__main__":
    sys.exit(main())
