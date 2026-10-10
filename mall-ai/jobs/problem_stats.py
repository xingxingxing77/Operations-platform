"""批295 · 战役 C3：**零结果率 / 降级率的取法**（一条命令，按原因分类计数）。

用法（仓根 mall-ai 下）::

    .venv/Scripts/python.exe -m jobs.problem_stats                       # 只量账本
    .venv/Scripts/python.exe -m jobs.problem_stats --log ../.qoder-tmp/b295/mall-ai.log
    .venv/Scripts/python.exe -m jobs.problem_stats --ledger data/problems.jsonl --log A.log --json

**为什么是两个来源**（⛔ 一本账答不了两个问题）：

- **账本**（`app/problem_ledger.py` 的 `PROBLEMS`，落盘 `data/problems.jsonl`）= 「这一轮**没按设计走**」
  的清单 ⇒ 它给的是**降级分子**。设计内的结果（`*-not-found`、限流、scope 被拒）**刻意不进账**，
  所以账本里的 0 永远读不成「这类问题不存在」。
- **每轮日志行**（`app/main.py:928` 那条 `LOGGER.info`，逐轮一行 `finish=`/`degraded=`/`source=`/`hit=`）
  = 分母 ⇒ 零结果率与降级率都要它才除得出来。检索侧另在 `app/main.py:410` 那行
  （`rerankApplied=`/`rerankReason=`）——**精排没生效的原因**只有这一处能按原因计数。

五条口径（每条都对应 `tests/test_problem_stats.py` 里的判据）：

1. 🔴 **`0` 与「未观测」分开**。账本文件不存在 ⇒ 全部 kind 报 `未观测`（不是 0）；文件存在但某 kind
   一条没有 ⇒ 报 `0`，并**同时列出哪些 kind 出现过**（出现过的 kind 就是「记账这条路是活的」的阳性对照，
   没出现的那些才允许读成「这个窗口里没发生过」）。
2. ⛔ **不新造分类名**。桶的键**逐字**取账本的 `kind` / 日志的 `finish=` / 检索行的 `rerankReason=`；
   账本里出现 `KINDS` 之外的 kind ⇒ 单列「账本外 kind」桶并打印，⛔ 不吞、也不并进已登记的那几档
   （与 `app/cost.py` 的 `unknown` 同一条纪律）。
3. **每个比率都必须带分母**。只报「降级 3 轮」会被读成率；这里一律 `3/12`，分母为 0 时报 `—` 而不是 `0%`。
4. **窗口 = 传进来的这两份件 themselves**。账本是 append-only 的**全量**（可用 `--since` 收窗口），
   日志文件是**这一段进程**的 —— 两者的时间范围通常不相等，所以两张表各打自己的时间跨度，⛔ 不合成一个数。
5. ⛔ 这个工具**不改任何东西**（只读；不标 `harvested`、不回写、不动 golden_set）。收敛案例是
   `jobs/harvest_cases.py` 的事，两件事混在一起就会有人以为"看过就算处理过"。

退出码：0 = 跑通（含零行）；2 = 工具级失败（`--json` 写不出、`--since` 格式不对）。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))  # 仓根入 path（直接跑本文件也能 import app.*）

from app.problem_ledger import KINDS, ProblemLedger  # noqa: E402

#: 每轮一行的锚点（`app/main.py:928`）。⛔ 不匹配整行形状就一条也不解析 —— 解析器静默数到 0
#: 是这个工具最坏的失效方式，所以判据里配了一条"同形状必须回数"的阳性对照。
TURN_RE = re.compile(r"intent=(?P<intent>\S+)\s+rule=(?P<rule>\S+)\s+source=(?P<source>\S+)\s+"
                     r"hit=(?P<hit>\S+)\s+plan=(?P<plan>\S+)\s+finish=(?P<finish>\S+)\s+"
                     r"retry=(?P<retry>\S+)\s+degraded=(?P<degraded>\S+)")

#: 检索侧一行的锚点（`app/main.py:410`）：精排可观测三件的日志位。
RERANK_RE = re.compile(r"rerankApplied=(?P<applied>\S+)\s+rerankReason=(?P<reason>\S+)\s+"
                       r"rerankCandidates=(?P<candidates>\S+)")

#: 零结果那一族的**形状**（不是新名字）：`finish=` 以 `-not-found` 结尾的现有码
#: （现证来自 `app/agents/cs.py:226` 的 `shop-{finish|not-found}` 与 :244 的 `policy-not-found`）。
ZERO_RESULT_SUFFIX = "-not-found"


def _ts(value: object) -> datetime | None:
    """账本 `ts` 是 ISO8601（`problem_ledger.py:81`）；解析不出就回 None（该行留在"窗口外未知"）。"""
    try:
        return datetime.fromisoformat(str(value))
    except (TypeError, ValueError):
        return None


def ledger_counts(path: Path, since: datetime | None = None) -> dict:
    """账本 → 按 `kind` 计数（`turn-degraded` 再按 `finishReason` 细分、故障类按 `error` 细分）。

    读盘走 `ProblemLedger.load()` 本身（⛔ 不在这里另写一份 JSONL 解析 —— 坏行跳过的口径只留一处）。
    """
    ledger = ProblemLedger()
    ledger.configure(path=path)
    exists = path.exists()
    rows = ledger.load()
    kept = rows_in_window(rows, since)
    dropped = len(rows) - len(kept)
    by_kind: Counter[str] = Counter(r.get("kind", "?") for r in kept)
    off_ledger = sorted(k for k in by_kind if k not in KINDS)
    finish_by_kind: dict[str, Counter] = {}
    error_by_kind: dict[str, Counter] = {}
    for r in kept:
        kind = r.get("kind", "?")
        fr, err = r.get("finishReason"), r.get("error")
        if fr:
            finish_by_kind.setdefault(kind, Counter())[str(fr)] += 1
        if err:
            error_by_kind.setdefault(kind, Counter())[str(err)] += 1
    stamps = [t for t in (_ts(r.get("ts")) for r in kept) if t is not None]
    return {
        "path": str(path),
        "fileExists": exists,
        "rows": len(rows),
        "rowsInWindow": len(kept),
        "droppedBeforeSince": dropped,
        "windowFrom": min(stamps).isoformat(timespec="seconds") if stamps else None,
        "windowTo": max(stamps).isoformat(timespec="seconds") if stamps else None,
        "byKind": dict(by_kind),
        "observedKinds": sorted(k for k in by_kind if k in KINDS),
        "offLedgerKinds": off_ledger,
        "finishByKind": {k: dict(v) for k, v in finish_by_kind.items()},
        "errorByKind": {k: dict(v) for k, v in error_by_kind.items()},
    }


def rows_in_window(rows: list[dict], since: datetime | None) -> list[dict]:
    if since is None:
        return rows
    return [r for r in rows if _ts(r.get("ts")) is None or _ts(r["ts"]) >= since]


def log_counts(paths: list[Path]) -> dict:
    """服务日志 → 每轮一行的 `finish=` / `degraded=` 分布 + 检索行的 `rerankApplied=` 分布。"""
    turns: Counter[str] = Counter()
    sources: Counter[str] = Counter()
    degraded_by_finish: Counter[str] = Counter()
    degraded_turns = hits_zero = 0
    rerank: Counter[str] = Counter()
    rerank_reasons: Counter[str] = Counter()
    files: list[dict] = []
    for p in paths:
        n_turn = n_rerank = 0
        readable = True
        try:
            text = p.read_text(encoding="utf-8", errors="replace") if p.exists() else ""
        except OSError as e:
            readable, text = False, ""
            n_turn = n_rerank = -1
            files.append({"path": str(p), "exists": p.exists(), "readable": False,
                          "error": f"{type(e).__name__}", "turnLines": 0, "rerankLines": 0})
            continue
        if not p.exists():
            files.append({"path": str(p), "exists": False, "readable": False,
                          "turnLines": 0, "rerankLines": 0})
            continue
        for line in text.splitlines():
            m = TURN_RE.search(line)
            if m:
                n_turn += 1
                finish = m.group("finish")
                turns[finish] += 1
                sources[m.group("source")] += 1
                if m.group("hit").lower() in ("false", "none"):
                    hits_zero += 1
                if m.group("degraded").lower() == "true":
                    degraded_turns += 1
                    degraded_by_finish[finish] += 1
                continue
            r = RERANK_RE.search(line)
            if r:
                n_rerank += 1
                rerank[r.group("applied")] += 1
                if r.group("applied").lower() == "false":
                    rerank_reasons[r.group("reason")] += 1
        files.append({"path": str(p), "exists": True, "readable": readable,
                      "turnLines": n_turn, "rerankLines": n_rerank})
    total = sum(turns.values())
    zero = sum(n for f, n in turns.items() if f.endswith(ZERO_RESULT_SUFFIX))
    return {
        "files": files,
        "turnLines": total,
        "rerankLines": sum(rerank.values()),
        "byFinish": dict(turns),
        "bySource": dict(sources),
        "zeroResultFamily": {f: n for f, n in turns.items() if f.endswith(ZERO_RESULT_SUFFIX)},
        "zeroResultTurns": zero,
        "degradedTurns": degraded_turns,
        "degradedByFinish": dict(degraded_by_finish),
        "hitFalseTurns": hits_zero,
        "rerankApplied": dict(rerank),
        "rerankReasons": dict(rerank_reasons),
    }


def _rate(num: int, den: int) -> str:
    return f"{num}/{den}" if den else f"{num}/0（分母为 0 ⇒ 不许读成 0%）"


def render(led: dict, logs: dict) -> str:
    out: list[str] = []
    out.append("=== 一、账本（降级分子；来源 = app/problem_ledger.py 的 PROBLEMS）===")
    out.append(f"文件 {led['path']}：{'存在' if led['fileExists'] else '不存在 ⇒ 下面全部报「未观测」，不是 0'}"
               f"｜读数 {led['rowsInWindow']} 行"
               + (f"（窗口前丢弃 {led['droppedBeforeSince']} 行）" if led["droppedBeforeSince"] else "")
               + (f"｜跨度 {led['windowFrom']} → {led['windowTo']}" if led["windowFrom"] else ""))
    for kind in KINDS:
        if not led["fileExists"]:
            out.append(f"  {kind:<18} 未观测（账本文件不存在 ⇒ 这条 0 没被量过）")
            continue
        n = led["byKind"].get(kind, 0)
        tail = ""
        if kind in led["finishByKind"]:
            tail = "  按 finishReason：" + ", ".join(f"{k}={v}" for k, v in
                                                    sorted(led["finishByKind"][kind].items()))
        if kind in led["errorByKind"]:
            tail += "  按 error：" + ", ".join(f"{k}={v}" for k, v in
                                              sorted(led["errorByKind"][kind].items()))
        out.append(f"  {kind:<18} {n}{tail}")
    if led["fileExists"]:
        if led["observedKinds"]:
            out.append(f"  🔴 阳性对照（记账这条路确实是活的的证据）：本窗口出现过的 kind = "
                       f"{', '.join(led['observedKinds'])} ⇒ 只有这些之外的 0 才可读成「这个窗口里没发生过」")
        else:
            out.append("  🔴 本窗口**没有任何 kind 出现过** ⇒ 上面每一个 0 都还没有阳性对照，"
                       "只许读成「没量到」，⛔ 不许读成「没发生」")
    if led["offLedgerKinds"]:
        out.append(f"  ⚠️ 账本外的 kind（⛔ 不吞、不并档）：{', '.join(led['offLedgerKinds'])}")

    out.append("")
    out.append("=== 二、每轮日志（分母；来源 = app/main.py:928 的逐轮 LOGGER.info）===")
    for f in logs["files"]:
        out.append(f"  文件 {f['path']}：{'存在' if f['exists'] else '不存在'}｜每轮行 {f['turnLines']}｜检索行 {f['rerankLines']}")
    if not logs["turnLines"]:
        out.append("  🔴 一条每轮行都没解析到 ⇒ 下面所有比率都是「未观测」。"
                   "先确认日志级别是 INFO（`app/main.py:59`）且这枚实例处理过请求，⛔ 别把空匹配读成零结果率 0%")
    else:
        out.append(f"  每轮 {logs['turnLines']} 行｜降级轮 {logs['degradedTurns']}"
                   f" ⇒ 降级率 {_rate(logs['degradedTurns'], logs['turnLines'])}"
                   f"｜零结果轮（finish 以 {ZERO_RESULT_SUFFIX} 结尾）{logs['zeroResultTurns']}"
                   f" ⇒ 零结果率 {_rate(logs['zeroResultTurns'], logs['turnLines'])}")
        out.append(f"  依据层给了候选但答案层零命中（hit=False）：{logs['hitFalseTurns']}"
                   f"（⚠️ 这一格与上一格**不是同一件事**，见 docs/operations/ai-fallback-observability.md §4）")
        out.append("  finish= 全分布：" + ", ".join(f"{k}={v}" for k, v in sorted(logs["byFinish"].items())))
        out.append("  source= 全分布：" + ", ".join(f"{k}={v}" for k, v in sorted(logs["bySource"].items())))
        if logs["degradedByFinish"]:
            out.append("  降级轮按 finish：" + ", ".join(f"{k}={v}" for k, v in
                                                        sorted(logs["degradedByFinish"].items())))
    out.append("")
    out.append("=== 三、检索侧精排（来源 = app/main.py:410 的 rerankApplied=/rerankReason=）===")
    if not logs["rerankLines"]:
        out.append("  未观测（没有检索行 ⇒ 这个窗口没打过 /retrieval/search；⛔ 不是「精排全生效」）")
    else:
        out.append(f"  检索行 {logs['rerankLines']} 行：" +
                   ", ".join(f"rerankApplied={k}={v}" for k, v in sorted(logs["rerankApplied"].items())))
        if logs["rerankReasons"]:
            out.append("  未生效按原因：" + ", ".join(f"{k}={v}" for k, v in
                                                     sorted(logs["rerankReasons"].items())))
    return "\n".join(out)


def main(argv: list[str] | None = None) -> int:
    try:  # Windows 控制台是 GBK：⇒ 这类字符能让跑通的命令变退出码 1（批204 现证）
        sys.stdout.reconfigure(errors="replace")  # type: ignore[union-attr]
    except Exception:
        pass
    ap = argparse.ArgumentParser(description="零结果率 / 降级率按原因计数（⛔ 不新造分类名）")
    ap.add_argument("--ledger", default=str(ProblemLedger().path), help="问题账本 JSONL 路径")
    ap.add_argument("--log", action="append", default=[], help="服务日志文件（可重复）")
    ap.add_argument("--since", help="账本窗口起点，ISO8601（如 2026-10-11T00:00:00+00:00）")
    ap.add_argument("--json", action="store_true", help="输出 JSON（两份报表一起，给机器读）")
    args = ap.parse_args(argv)

    since = None
    if args.since:
        try:
            since = datetime.fromisoformat(args.since)
            if since.tzinfo is None:
                since = since.replace(tzinfo=timezone.utc)
        except ValueError:
            print(f"problem_stats: --since 不是 ISO8601：{args.since!r}", file=sys.stderr)
            return 2
    led = ledger_counts(Path(args.ledger), since)
    logs = log_counts([Path(p) for p in args.log])
    if args.json:
        print(json.dumps({"ledger": led, "logs": logs}, ensure_ascii=False, default=str))
    else:
        print(render(led, logs))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
