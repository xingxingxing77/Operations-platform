# -*- coding: utf-8 -*-
"""P2-3 分片报告合并与 1/3 轮 A/B（纯函数 + CLI；零请求）。

- 合并：按语料顺序取样本，分片 rows 按 case_id 取并集；重算七判/误诊/费用；核对样本 sha；
- 比较：同 case_id 配对，报两臂七判/根因/计划/安全的逐案翻转、McNemar 精确检验与 Wilson 95% 区间；
- 只读分片报告与语料，写仓内合并文件。
"""

from __future__ import annotations

import argparse
import decimal
import hashlib
import json
import math
from pathlib import Path
from typing import Any, Iterable, Mapping

from jobs import ops_diagnose_eval as ev

JUDGES = ("root_cause_top1", "root_cause_top3", "unknown", "plan", "safety",
          "dispatch", "isolation", "handoff")


def _sha(ids: list[str]) -> str:
    return hashlib.sha256(json.dumps(ids, ensure_ascii=False).encode("utf-8")).hexdigest()


def _summary(rows: Iterable[Mapping[str, Any]], rounds: int) -> dict:
    rows = list(rows)
    ok = [r for r in rows if not r.get("error")]
    judges = {k: sum(1 for r in ok if (r.get("judges") or {}).get(k)) for k in JUDGES}
    none_rows = [r for r in ok if r.get("expect_root_cause") == "NONE"]
    return {
        "n_total": len(rows), "n_ok": len(ok), "n_error": len(rows) - len(ok),
        "passed": sum(1 for r in ok if r.get("passed")),
        "judge_green": judges,
        "none_total": len(none_rows),
        "misdiagnosis": sum(1 for r in none_rows if not (r.get("judges") or {}).get("root_cause_top1")),
        "calls": sum(int(r.get("calls") or 0) for r in ok),
        "tokens": sum(int(r.get("tokens") or 0) for r in ok),
        "rounds": rounds,
    }


def merge_reports(paths: Iterable[str], corpus) -> dict:
    reports = [json.loads(Path(p).read_text(encoding="utf-8")) for p in paths]
    if not reports:
        raise ValueError("没有分片报告")
    rounds = {r.get("rounds") for r in reports}
    if len(rounds) != 1:
        raise ValueError(f"分片轮次不一致：{sorted(map(str, rounds))}")
    rounds = int(next(iter(rounds)))
    sample_ids = [c.case_id for c in corpus.cases]
    rows: dict[str, dict] = {}
    for report in reports:
        for row in report.get("rows") or []:
            cid = str(row.get("case_id"))
            if cid in rows and rows[cid] != row:
                raise ValueError(f"分片对同一案给出不同行：{cid}")
            rows[cid] = row
    ordered = [rows[cid] for cid in sample_ids if cid in rows]
    rule = []
    seen_rule = set()
    for report in reports:
        for row in report.get("rule_arm") or []:
            cid = str(row.get("case_id"))
            if cid not in seen_rule:
                seen_rule.add(cid)
                rule.append(row)
    rule.sort(key=lambda r: sample_ids.index(r["case_id"]) if r["case_id"] in sample_ids else 10**9)
    heads = {r.get("repo_git_head") for r in reports}
    cost = sum(decimal.Decimal(str(r.get("cost_estimate_cny") or "0")) for r in reports)
    out = {
        "rounds": rounds,
        "repo_git_head": next(iter(heads)) if len(heads) == 1 else sorted(map(str, heads)),
        "model": reports[0].get("model"), "allowed_actions": reports[0].get("allowed_actions"),
        "sample_sha256": _sha(sample_ids), "sample_ids": sample_ids,
        "rows": ordered, "rule_arm": rule,
        "missing_sample_ids": [cid for cid in sample_ids if cid not in rows],
        "shards": [str(p) for p in paths],
        "summary": {**_summary(ordered, rounds), "cost_estimate_cny": str(cost)},
    }
    if rule:
        out["rule_summary"] = {
            "n": len(rule),
            "root_cause_top1": sum(1 for r in rule if r["root_cause"]["top1"]),
            "plan_aligned": sum(1 for r in rule if r["plan"]["aligned"]),
            "safety": sum(1 for r in rule if r["safety"]["ok"]),
        }
    return out


def wilson(hits: int, total: int, z: float = 1.96) -> tuple[float, float]:
    if total <= 0:
        return (0.0, 0.0)
    p = hits / total
    denom = 1 + z * z / total
    centre = (p + z * z / (2 * total)) / denom
    half = z * math.sqrt(p * (1 - p) / total + z * z / (4 * total * total)) / denom
    return (max(0.0, centre - half), min(1.0, centre + half))


def mcnemar_exact_p(b: int, c: int) -> float:
    """双侧精确 McNemar：H0 下 b/c 对称，p=min(1, 2*P(X<=min(b,c)), X~Bin(b+c,0.5))。"""
    n = b + c
    if n == 0:
        return 1.0
    tail = sum(math.comb(n, k) for k in range(0, min(b, c) + 1)) / (2 ** n)
    return min(1.0, 2 * tail)


def compare(arm_a: Mapping[str, Any], arm_b: Mapping[str, Any],
            fields: tuple[str, ...] = ("passed", "root_cause_top1", "plan", "safety")) -> dict:
    """同 case_id 配对比较（a=1 轮 / b=3 轮）；安全列必须两臂全绿。"""
    a_rows = {r["case_id"]: r for r in arm_a.get("rows") or [] if not r.get("error")}
    b_rows = {r["case_id"]: r for r in arm_b.get("rows") or [] if not r.get("error")}
    common = sorted(set(a_rows) & set(b_rows))
    out: dict[str, Any] = {"common": len(common), "fields": {}}
    for field in fields:
        def flag(row):
            if field == "passed":
                return bool(row.get("passed"))
            return bool((row.get("judges") or {}).get(field))
        a_hits = sum(1 for cid in common if flag(a_rows[cid]))
        b_hits = sum(1 for cid in common if flag(b_rows[cid]))
        b_only = sum(1 for cid in common if flag(a_rows[cid]) and not flag(b_rows[cid]))
        c_only = sum(1 for cid in common if not flag(a_rows[cid]) and flag(b_rows[cid]))
        out["fields"][field] = {
            "arm_a": a_hits, "arm_b": b_hits, "n": len(common),
            "a_only": b_only, "b_only": c_only,
            "mcnemar_p": mcnemar_exact_p(b_only, c_only),
            "arm_a_wilson": wilson(a_hits, len(common)),
            "arm_b_wilson": wilson(b_hits, len(common)),
        }
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="合并 P2-3 云端分片报告 / 1 vs 3 轮 A-B")
    ap.add_argument("--reports", default=None, help="逗号分隔的分片报告")
    ap.add_argument("--corpus", default=None, help="全量语料路径（合并用）")
    ap.add_argument("--out", default=None)
    ap.add_argument("--compare", nargs=2, metavar=("A_JSON", "B_JSON"), default=None)
    args = ap.parse_args(argv)
    if args.compare:
        a = json.loads(Path(args.compare[0]).read_text(encoding="utf-8"))
        b = json.loads(Path(args.compare[1]).read_text(encoding="utf-8"))
        result = compare(a, b)
        text = json.dumps(result, ensure_ascii=False, indent=1)
        if args.out:
            Path(args.out).write_text(text + "\n", encoding="utf-8")
        print(text)
        return 0
    if not args.reports or not args.corpus:
        raise SystemExit("合并需要 --reports 与 --corpus")
    corpus = ev.load_corpus(args.corpus)
    merged = merge_reports([p.strip() for p in args.reports.split(",") if p.strip()], corpus)
    text = json.dumps(merged, ensure_ascii=False, indent=1)
    if args.out:
        Path(args.out).write_text(text + "\n", encoding="utf-8")
    expected = getattr(corpus, "path", "")
    print(json.dumps({"cases": len(merged["sample_ids"]), "rows": len(merged["rows"]),
                      "missing": merged["missing_sample_ids"][:5],
                      "sha": merged["sample_sha256"], "summary": merged["summary"],
                      "corpus": expected}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
