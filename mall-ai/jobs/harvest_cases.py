"""批207 · 收敛工具：问题账本 → golden_set **草案**（自进化闭环的"账变回归集"那一环）。

用法（仓根 mall-ai 下）::

    .venv/Scripts/python.exe -m jobs.harvest_cases              # 默认路径
    .venv/Scripts/python.exe -m jobs.harvest_cases --min-times 2 --out evals/harvested_draft.json

规则四条（每条都有判据，见 `tests/test_harvest.py`）：

1. **只收没收过的**：账本行带 `harvested` 位，收过的不再重复出草案；收完**整份回写**账本
   （`ProblemLedger.save`，临时文件+替换）。
2. **⛔ 草案不进 golden_set.json**：产出缺省落在**账本同目录**（`data/harvested_draft.json`；要落 `evals/` 得显式 `--out`），
   `expect` 一律 `null` —— 期望值必须**人审补写**（哪一问该路由到哪、该答什么，是口径决定，不是工具猜的）。
   这与 golden_set 自己那条 note 同族：⛔ 不许把缺口当"期望"读。
3. **分桶限量**：按 `(kind, intent_rule)` 分桶，每桶最多 3 条样例（带源 traceId 清单），
   防一次故障风暴把草案撑成另一本流水账。
4. 🔴 **草案是合并不是覆盖**（批211 现证的缺陷：旧版每轮整份重写 ⇒ 上一轮立案、**尚未人审**的条目被抹掉）：
   读旧草案 ⇒ 按 `sig`（`kind|rule|首条 traceId`）去重合并 ⇒ 新案**续号追加**；
   旧草案读不出（坏 JSON / 缺 `cases`）⇒ **中止并回 2**，⛔ 不许在人审文件损坏时把它盖掉。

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
            "sig": f"{kind}|{rule}|{traces[0] if traces else ''}",
            "text": str(sample.get("content") or "")[:CONTENT_CHARS] or None,
            "expect": None,                      # ⛔ 人审补写，工具不猜
            "note": (f"kind={kind} rule={rule} 出现 {len(group)} 次；"
                     f"finishReason={group[0].get('finishReason') or '-'}；"
                     f"样例 traceId={traces}；error={str(group[0].get('error') or '-')[:120]}"),
        })
        collected.extend(group)
    return cases, collected


def merge_cases(existing: list[dict], fresh: list[dict], *, today: str | None = None) -> list[dict]:
    """🔴 合并而不是覆盖（批211 现证的缺陷 #3：旧版每轮整份重写草案 ⇒ 上一轮立案、尚未人审的条目被抹掉）。

    - 已存在的条目**逐字保留**（人已补写的 `expect` 永远不被工具改回去）；
    - 新案按 `sig` 去重后**追加**，id **续号**（接着现存今天那批的最大序号往后编，⛔ 不复用 ⇒ 不与旧案撞号）；
    - 没带 `sig` 的历史条目按 `id` 兜底去重。
    """
    out = [dict(c) for c in existing]
    seen_sig = {c.get("sig") for c in out if c.get("sig")}
    seen_id = {c.get("id") for c in out}
    prefix = f"harvest-{today or datetime.now(timezone.utc).strftime('%Y%m%d')}-"
    max_n = 0
    for c in out:
        cid = str(c.get("id") or "")
        if cid.startswith(prefix) and cid[len(prefix):].isdigit():
            max_n = max(max_n, int(cid[len(prefix):]))
    for c in fresh:
        sig = c.get("sig")
        if (sig and sig in seen_sig) or (not sig and c.get("id") in seen_id):
            continue
        max_n += 1
        new = dict(c)
        new["id"] = f"{prefix}{max_n:03d}"
        out.append(new)
        if sig:
            seen_sig.add(sig)
        seen_id.add(new["id"])
    return out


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

    # 🔴 读旧草案 ⇒ 合并（批211 缺陷 #3 的修法）。读不出**就中止**，⛔ 不许把人审文件当成"没有"再整份盖掉。
    prior_cases: list[dict] = []
    if out_path.exists():
        try:
            old = json.loads(out_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as e:
            print(f"harvest: 已有草案读不出（{type(e).__name__}: {e}）⇒ 中止，⛔ 不覆盖 {out_path}，账本未回写",
                  file=sys.stderr)
            return 2
        if not isinstance(old, dict) or not isinstance(old.get("cases"), list):
            print(f"harvest: 已有草案缺 cases 数组 ⇒ 中止，⛔ 不覆盖 {out_path}，账本未回写", file=sys.stderr)
            return 2
        prior_cases = old["cases"]
    merged = merge_cases(prior_cases, cases)

    draft = {
        "version": 2,
        "note": DRAFT_NOTE,
        "generatedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "cases": merged,
    }
    try:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(draft, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except OSError as e:
        print(f"harvest: 草案写不出（{type(e).__name__}: {e}）⇒ 收敛中止，账本未回写", file=sys.stderr)
        return 2

    if not args.dry_run and collected:
        PROBLEMS.save(_mark_collected(rows, collected))

    print(f"harvest: 账本 {len(rows)} 行 → 本次立案 {len(cases)} 桶 / 草案留 {len(merged)} 条"
          f"（min_times={args.min_times}，合并旧草案 {len(prior_cases)} 条）⇒ {out_path}"
          f"{'（dry-run：账本未回写）' if args.dry_run else ''}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
