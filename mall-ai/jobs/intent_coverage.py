"""A1 的前后读数工装：意图分层在 2409 条问法集（`evals/intent_set.json`）上的**覆盖率 / 精度 / 误伤率**（含阈值扫描）。

一张表三个轴（口径写在这里，⛔ 不在台账里复述）：
  · `fast` = 规则 fast-path 命中（`rule != "default"`）——「前」档就是这一条；
  · `near` = 第二层词面近邻兜住（前 miss、后命中）——「后」档涨出来的部分就是它；
  · 每档都配 **precision**（命中里意图对不对）与**误伤 FP**（`free`/`holdout` 里那些"本来就该回 default"的
    闲聊句被兜走的条数）⇒ ⛔ 只报覆盖率不报 precision 的分层是耍赖（把闲聊也改成导购就叫"覆盖涨了"）。
  · `holdout` 档（手写、不参与选型）**单独看一档**：阈值是在 `free` 上扫的，同集外那一档掉多少精度
    才是"这层能不能出仓"的数 —— 本批现测：`free` 侧兜住 460/1894，`holdout` 侧 3/34 且零错。

跑法：
    python jobs/intent_coverage.py                    # 前后 + 分切片
    python jobs/intent_coverage.py --scan             # 阈值扫描（选 `NN_MIN_SCORE` / `NN_MIN_MARGIN` 用）
    python jobs/intent_coverage.py --out bench/out/intent_coverage.json
"""

from __future__ import annotations

import argparse
import json
import sys
import time
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.agents import cs, intent_nn  # noqa: E402
from app.agents.cs import INTENT_CHITCHAT, classify  # noqa: E402

FREE_TIER = "free"
HOLDOUT_TIER = "holdout"
DEFAULT_RULE = "default"


def _tally(rows: list[dict]) -> dict:
    """rows = `[{expect, got, rule, tier}]` ⇒ 命中率 + 命中精度，按 `tier:expect` 切片。

    两个口径要分清（⛔ 别混着报）：`hitRate` = 规则表 + 近邻层的**总命中**；`nearestRate` = 只数近邻层那部分。
    """
    hit = [r for r in rows if r["rule"] != DEFAULT_RULE]
    by: dict[str, dict[str, int]] = {}
    for row in rows:
        cell = by.setdefault(f"{row['tier']}:{row['expect']}", {"n": 0, "hit": 0, "ok": 0})
        cell["n"] += 1
        if row["rule"] != DEFAULT_RULE:
            cell["hit"] += 1
            if row["got"] == row["expect"]:
                cell["ok"] += 1
    return {
        "n": len(rows),
        "hitRate": round(len(hit) / len(rows), 4) if rows else 0.0,
        "nearestRate": round(sum(1 for r in rows if r["rule"] == cs.RULE_NEAREST) / len(rows), 4) if rows else 0.0,
        "hitPrecision": round(sum(1 for r in hit if r["got"] == r["expect"]) / len(hit), 4) if hit else None,
        "intentAccuracy": round(sum(1 for r in rows if r["got"] == r["expect"]) / len(rows), 4) if rows else 0.0,
        "bySlice": {k: {**v, "hitRate": round(v["hit"] / v["n"], 4) if v["n"] else 0.0,
                        "precision": round(v["ok"] / v["hit"], 4) if v["hit"] else None} for k, v in sorted(by.items())},
    }


def _run(cases: list[dict], layered: bool) -> list[dict]:
    out = []
    for case in cases:
        intent, rule = classify(case["text"], layered=layered)
        out.append({"expect": case["expect"], "got": intent, "rule": rule, "tier": case["tier"],
                    "family": case["family"]})
    return out


def measure(cases: list[dict]) -> dict:
    before = _run(cases, layered=False)
    after = _run(cases, layered=True)
    changed = [{"expect": b["expect"], "got": a["got"], "rule": a["rule"], "tier": b["tier"],
                "family": b["family"]}
               for b, a in zip(before, after) if b["rule"] == DEFAULT_RULE and a["rule"] != DEFAULT_RULE]
    kept = sum(1 for b, a in zip(before, after) if b["rule"] != DEFAULT_RULE and a["rule"] != b["rule"])
    near_ok = sum(1 for r in changed if r["got"] == r["expect"])
    fp = sum(1 for r in changed if r["expect"] == INTENT_CHITCHAT)
    return {
        "before": _tally(before),
        "after": _tally(after),
        "layer2": {
            "fired": len(changed),
            "firedPrecision": round(near_ok / len(changed), 4) if changed else None,
            "chitchatFalsePositive": fp,
            "ruleTierChanged": kept,          # ⛔ 必须为 0：第二层只在整表落空时才跑，动了 fast-path 就是破口径
            "byFamily": dict(Counter(f"{r['tier']}:{r['family']}" for r in changed)),
        },
    }


def scan(cases: list[dict]) -> list[dict]:
    """阈值扫描：只喂 `free` + `holdout` 两档（都是 fast-path 必落空的盲区），⛔ 选型不看 `keyword`/`misroute`。

    两道闸各扫一轴（另一轴保持在当前值）——「这道闸在当前取值下有没有牙」就是靠这张表判的，
    批263 因此先把余量闸摘了、量出它有牙之后又装回来（读数进 `docs/testing.md`）。
    """
    blind = [c for c in cases if c["tier"] in (FREE_TIER, HOLDOUT_TIER)]
    rows = []
    origin = (cs.NN_MIN_SCORE, cs.NN_MIN_MARGIN)
    try:
        for score in (0.15, 0.20, 0.25, 0.30, 0.35, 0.40):
            cs.NN_MIN_SCORE, cs.NN_MIN_MARGIN = score, origin[1]
            rows.append(_scan_row(blind, "minScore", score))
        for margin in (0.00, 0.05, 0.10, 0.15):
            cs.NN_MIN_SCORE, cs.NN_MIN_MARGIN = origin[0], margin
            rows.append(_scan_row(blind, "minMargin", margin))
    finally:
        cs.NN_MIN_SCORE, cs.NN_MIN_MARGIN = origin
    return rows


def _scan_row(blind: list[dict], axis: str, value: float) -> dict:
    out = [classify(c["text"]) for c in blind]
    fired = [(c, r) for c, r in zip(blind, out) if r[1] == cs.RULE_NEAREST]
    ok = sum(1 for c, r in fired if r[0] == c["expect"])
    fp = sum(1 for c, r in fired if c["expect"] == INTENT_CHITCHAT)
    overlaps = [intent_nn.score(c["text"])[0][2] for c, _ in fired if intent_nn.score(c["text"])]
    return {axis: value, "otherAxis": cs.NN_MIN_MARGIN if axis == "minScore" else cs.NN_MIN_SCORE,
            "fired": len(fired), "coverage": round(len(fired) / len(blind), 4),
            "precision": round(ok / len(fired), 4) if fired else None, "chitchatFP": fp,
            "minOverlapAmongFired": min(overlaps) if overlaps else None}


def _print_table(result: dict) -> None:
    b, a, l2 = result["before"], result["after"], result["layer2"]
    print(f"{'':10}{'总命中':>12}{'其中近邻档':>14}{'命中精度':>12}{'意图正确率':>14}")
    print(f"{'前':10}{b['hitRate']:>12.4f}{b['nearestRate']:>14.4f}{str(b['hitPrecision']):>12}{b['intentAccuracy']:>14.4f}")
    print(f"{'后':10}{a['hitRate']:>12.4f}{a['nearestRate']:>14.4f}{str(a['hitPrecision']):>12}{a['intentAccuracy']:>14.4f}")
    print(f"第二层：兜住 {l2['fired']} 条 / 其中意图正确 {l2['firedPrecision']} / 误伤闲聊 {l2['chitchatFalsePositive']}"
          f" / 改动 fast-path 归属 {l2['ruleTierChanged']}（必须 0）")
    print("\n切片（前 → 后 命中率 | 后精度）：")
    for key, cell in a["bySlice"].items():
        bc = b["bySlice"].get(key, {})
        print(f"  {key:32s} n={cell['n']:5d}  {bc.get('hitRate', 0):.4f} → {cell['hitRate']:.4f}"
              f"  precision={cell['precision']}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--set", default="evals/intent_set.json")
    parser.add_argument("--out", default="bench/out/intent_coverage.json")
    parser.add_argument("--scan", action="store_true", help="只跑阈值扫描")
    parser.add_argument("--no-write", action="store_true")
    args = parser.parse_args(argv)

    doc = json.loads(Path(args.set).read_text(encoding="utf-8"))
    cases = doc["cases"]
    started = time.perf_counter()
    result = {"cases": len(cases), "seed": doc.get("seed"), "thresholds": {
        "minScore": cs.NN_MIN_SCORE, "minMargin": cs.NN_MIN_MARGIN, "ruleName": cs.RULE_NEAREST},
        "wallSeconds": None}
    if args.scan:
        result["scan"] = scan(cases)
        for row in result["scan"]:
            axis, value = next(iter([(k, v) for k, v in row.items() if k in ("minScore", "minMargin")]))
            print(f"{axis}={value} other={row['otherAxis']} fired={row['fired']:5d} "
                  f"coverage={row['coverage']:.4f} precision={row['precision']} "
                  f"chitchatFP={row['chitchatFP']} minOverlap={row['minOverlapAmongFired']}")
    else:
        result.update(measure(cases))
        _print_table(result)
    result["wallSeconds"] = round(time.perf_counter() - started, 2)
    if not args.no_write:
        out = Path(args.out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(result, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
        print(f"\n写入 {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
