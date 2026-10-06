"""批207 · 收敛工具：问题账本 → golden_set **草案**（自进化闭环的"账变回归集"那一环）。

用法（仓根 mall-ai 下）::

    .venv/Scripts/python.exe -m jobs.harvest_cases              # 默认路径
    .venv/Scripts/python.exe -m jobs.harvest_cases --min-times 2 --out evals/harvested_draft.json

规则三条（每条都有判据，见 `tests/test_harvest.py`）：

1. **只收没收过的**：账本行带 `harvested` 位，收过的不再重复出草案；收完**整份回写**账本
   （`ProblemLedger.save`，临时文件+替换）。
2. **⛔ 草案不进 golden_set.json**：产出落在 `evals/harvested_draft.json`，`expect` 一律
   `null` —— 期望值必须**人审补写**（哪一问该路由到哪、该答什么，是口径决定，不是工具猜的）。
   这与 golden_set 自己那条 note 同族：⛔ 不许把缺口当"期望"读。
3. **分桶限量**：按 `(kind, intent_rule)` 分桶，每桶最多 3 条样例（带源 traceId 清单），
   防一次故障风暴把草案撑成另一本流水账。

退出码：0 = 跑通（含零案例）；2 = 账本读不出等工具级失败。🔴 控制台是 GBK —— `main()` 第一行
就 `reconfigure(errors="replace")`（批204 现证：摘要里的 `⇒` 能让**跑通的两段**退出码变 1，
自动化只看退出码就被误红）。
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))  # 仓根入 path（直接跑本文件也能 import app.*）

from app.problem_ledger import CONTENT_CHARS, KINDS, PROBLEMS  # noqa: E402

#: 参与收敛的失败类型（全集；加了新 kind 不用改这里 —— 收敛面就是"所有问题"）
HARVESTABLE_KINDS: frozenset[str] = frozenset(KINDS)

#: 每个桶最多带几条样例进草案
SAMPLES_PER_BUCKET = 3

DRAFT_NOTE = ("自动 harvested 草案——⛔ 人审后才能进 golden_set.json：expect 一律 null，"
              "期望值（该路由到哪/该答什么）由人补写；带 knownGap 语义的条目不许当'期望'读。")


def harvest(rows: list[dict], *, min_times: int = 1) -> tuple[list[dict], list[dict]]:
    """纯函数：账本行 → (草案 cases, 本次收掉的行)。

    `min_times`：同桶问题至少出现几次才值得立案（1 = 每案都出；调大可滤一次性抖动）。
    """
    buckets: dict[tuple[str, str], list[dict]] = defaultdict(list)
    for row in rows:
        if row.get("harvested"):
            continue
        kind = row.get("kind") or ""
        if kind not in HARVESTABLE_KINDS:
            continue
        rule = str(row.get("rule") or "unknown")
        buckets[(kind, rule)].append(row)

    cases: list[dict] = []
    collected: list[dict] = []
    n = 0
    for (kind, rule), group in sorted(buckets.items()):
        if len(group) < max(1, int(min_times)):
            continue
        traces = [str(r.get("traceId") or "") for r in group[:SAMPLES_PER_BUCKET]]
        sample = next((r for r in group if r.get("content")), {})
        n += 1
        cases.append({
            "id": f"harvest-{datetime.now(timezone.utc).strftime('%Y%m%d')}-{n:03d}",
            "check": "intent",
            "text": str(sample.get("content") or "")[:CONTENT_CHARS] or None,
            "expect": None,                      # ⛔ 人审补写，工具不猜
            "note": (f"kind={kind} rule={rule} 出现 {len(group)} 次；"
                     f"finishReason={group[0].get('finishReason') or '-'}；"
                     f"样例 traceId={traces}；error={str(group[0].get('error') or '-')[:120]}"),
        })
        collected.extend(group)
    return cases, collected


def _mark_collected(rows: list[dict], collected: list[dict]) -> list[dict]:
    """按**对象身份**标记本次收掉的行（id() 比 traceId 稳：同一 traceId 理论上只有一行，但不赌）。"""
    collected_ids = {id(r) for r in collected}
    out = []
    for row in rows:
        if id(row) in collected_ids:
            row = dict(row)
            row["harvested"] = True
            row["harvestedAt"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
        out.append(row)
    return out


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(errors="replace")   # 批204：GBK 控制台不许让退出码误红
        sys.stderr.reconfigure(errors="replace")
    ap = argparse.ArgumentParser(description="问题账本 → golden_set 草案")
    ap.add_argument("--ledger", default=str(PROBLEMS.path), help="问题账本 JSONL 路径")
    ap.add_argument("--out", default=None, help="草案输出路径（缺省 = 账本同目录 harvested_draft.json）")
    ap.add_argument("--min-times", type=int, default=1, help="同桶问题至少出现几次才立案")
    ap.add_argument("--dry-run", action="store_true", help="只出草案、不回写账本")
    args = ap.parse_args(argv)

    PROBLEMS.configure(path=args.ledger)
    rows = PROBLEMS.load()
    cases, collected = harvest(rows, min_times=args.min_times)

    out_path = Path(args.out) if args.out else PROBLEMS.path.parent / "harvested_draft.json"
    draft = {
        "version": 1,
        "note": DRAFT_NOTE,
        "generatedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "cases": cases,
    }
    try:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(draft, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except OSError as e:
        print(f"harvest: 草案写不出（{type(e).__name__}: {e}）⇒ 收敛中止，账本未回写", file=sys.stderr)
        return 2

    if not args.dry_run and collected:
        PROBLEMS.save(_mark_collected(rows, collected))

    print(f"harvest: 账本 {len(rows)} 行 → 立案 {len(cases)} 桶（min_times={args.min_times}）"
           f"⇒ 草案 {out_path}{'（dry-run：账本未回写）' if args.dry_run else ''}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
