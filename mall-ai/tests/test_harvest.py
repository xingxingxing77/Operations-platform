"""批207 判据：harvest 工具（账本 → golden_set 草案）。

闭环里最危险的一格是「工具自动改判据集」—— 所以规则钉死：
- ⛔ `expect` 恒为 `null`，产出永远只是**草案**（人审补写期望后才进 golden_set.json）；
- 已收过的行不再重复立案（`harvested` 位），收完整份回写账本；
- 同桶限量 3 条样例、`min_times` 滤一次性抖动；
- CLI 端到端：坏行跳过、空账退出码 0、草案写不出时**不回写账本**（两半要么都成要么都不动）。
"""

from __future__ import annotations

import json

import pytest

from app.problem_ledger import PROBLEMS
from jobs.harvest_cases import harvest, main

TID_A = "c35aecce733f4f9491f24942d9e36b4f"
TID_B = "0123456789abcdef0123456789abcdef"

ROW_DEGRADED = {"ts": "t1", "kind": "turn-degraded", "traceId": TID_A, "content": "预售多久发货",
                "intent": "POLICY", "rule": "policy-shipping", "finishReason": "policy-channel-unavailable"}
ROW_GRAPH_ERR = {"ts": "t2", "kind": "graph-error", "traceId": TID_B, "content": "我的订单呢",
                 "error": "TypeError: bad node"}


def _row(row: dict, **over) -> dict:
    return {**row, **over}


# ---------- 纯函数层 ----------

def test_1_harvest_buckets_and_never_guesses_expect():
    """判据①：分桶立案、`expect` 恒 null（工具不猜期望）、id 带日期、note 带 kind/rule/次数。"""
    rows = [_row(ROW_DEGRADED), _row(ROW_DEGRADED, traceId=TID_B, content="能退吗"),
            _row(ROW_GRAPH_ERR)]
    cases, collected = harvest(rows)
    assert len(cases) == 2 and len(collected) == 3
    by_note = {c["note"].split("；")[0]: c for c in cases}
    policy = by_note["kind=turn-degraded rule=policy-shipping 出现 2 次"]
    assert policy["expect"] is None, "⛔ 期望值必须人审补写，工具不许猜"
    assert policy["text"] in ("预售多久发货", "能退吗")
    assert policy["id"].startswith("harvest-") and "check" in policy
    assert TID_A in policy["note"] and TID_B in policy["note"], "样例要带源 traceId，可回溯到 trace"


def test_2_harvested_rows_never_return_and_min_times_filters():
    """判据②：harvested 位跳过；`min_times=2` 滤掉只出现一次的桶（阳性对照：两次的桶还在）。"""
    rows = [_row(ROW_DEGRADED), _row(ROW_GRAPH_ERR, harvested=True, harvestedAt="x")]
    cases, _ = harvest(rows, min_times=2)
    assert cases == [], "单独一次 + 已收过的都不立案"

    rows2 = [_row(ROW_DEGRADED), _row(ROW_DEGRADED, traceId=TID_B, content="能退吗"),
             _row(ROW_GRAPH_ERR)]
    cases2, _ = harvest(rows2, min_times=2)
    assert len(cases2) == 1 and "turn-degraded" in cases2[0]["note"], "出现两次的桶仍在"


def test_3_unknown_kind_is_ignored():
    """判据③：集合外的 kind 不收敛（账本嘴上说不吞、工具这边按白名单走）。"""
    cases, collected = harvest([_row(ROW_DEGRADED, kind="made-up-kind")])
    assert cases == [] and collected == []


# ---------- CLI 端到端 ----------

@pytest.fixture
def ledger_file(tmp_path):
    return tmp_path / "problems.jsonl"


def _write_ledger(path, rows: list[dict]) -> None:
    path.write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows), encoding="utf-8")


def test_4_cli_end_to_end_harvest_then_marks_ledger(ledger_file, tmp_path):
    """判据④ 端到端：真账本文件 → 草案落盘 → 只有本次收掉的行被标 harvested（坏行原样保留）。"""
    good = _row(ROW_DEGRADED)
    good2 = _row(ROW_DEGRADED, traceId=TID_B, content="能退吗")
    ledger_file.write_text(
        json.dumps(good, ensure_ascii=False) + "\n"
        + "{坏行\n"
        + json.dumps(good2, ensure_ascii=False) + "\n", encoding="utf-8")
    out = tmp_path / "harvested_draft.json"

    rc = main(["--ledger", str(ledger_file), "--out", str(out)])
    assert rc == 0
    draft = json.loads(out.read_text(encoding="utf-8"))
    assert len(draft["cases"]) == 1 and draft["cases"][0]["expect"] is None
    assert "人审" in draft["note"]

    kept = [json.loads(line) for line in ledger_file.read_text(encoding="utf-8").splitlines()]
    harvested = [r for r in kept if r.get("harvested")]
    assert len(harvested) == 2, "恰收掉本次两行"
    assert all("harvestedAt" in r for r in harvested)

    # 第二跑：没有未收的了 ⇒ 本次零立案，但🔴 草案里第一轮那条**必须还在**（批212 改的正是这一格）
    # ⚠️ 沿革：本行原来断言 `cases == []` —— 那是把缺陷 #3（每轮整份覆盖草案）钉成了期望（批211 活体现证）。
    rc2 = main(["--ledger", str(ledger_file), "--out", str(out)])
    assert rc2 == 0
    draft2 = json.loads(out.read_text(encoding="utf-8"))
    assert len(draft2["cases"]) == 1, "合并语义：本次零立案 ⇒ 旧条目原样留着，⛔ 不许被空结果覆盖掉"
    assert draft2["cases"][0]["id"] == draft["cases"][0]["id"], "旧条目 id 不许被重新编号"
    assert draft2["version"] == 2


def test_5_dry_run_and_unwritable_out_keep_ledger_untouched(ledger_file, tmp_path):
    """判据⑤：--dry-run 不回写账本；草案写不出 ⇒ 收敛中止、账本一个字不动（退出码 2）。"""
    ledger_file.write_text(json.dumps(_row(ROW_GRAPH_ERR), ensure_ascii=False) + "\n", encoding="utf-8")
    before = ledger_file.read_text(encoding="utf-8")

    blocker = tmp_path / "blocker.txt"
    blocker.write_text("x", encoding="utf-8")
    rc = main(["--ledger", str(ledger_file), "--out", str(blocker / "draft.json")])
    assert rc == 2
    assert ledger_file.read_text(encoding="utf-8") == before, "两半要么都成要么都不动"

    rc2 = main(["--ledger", str(ledger_file), "--out", str(tmp_path / "d2.json"), "--dry-run"])
    assert rc2 == 0
    assert json.loads((tmp_path / "d2.json").read_text(encoding="utf-8"))["cases"], "dry-run 出草案"
    assert ledger_file.read_text(encoding="utf-8") == before, "dry-run 账本未回写"


def test_6_merge_keeps_human_expect_and_never_refiles_same_sig(ledger_file, tmp_path):
    """判据⑥（批212 修缺陷 #3）：草案是**合并**——人已补的 `expect` 逐字留着、同 `sig` 不重复立案、id 续号。

    旧版每轮 `write_text(cases)` 整份覆盖 ⇒ 上一轮立案、**还没人审**的条目会在下一轮被抹掉（批211 活体现证：
    账本 2 行时 #1 `cases=1`、#2 `cases=0`，那条 `harvest-...-001` 没了）。
    🔴 变异 M9：把 `main()` 里的 `merged = merge_cases(...)` 改回 `merged = cases` ⇒ 本条第一格红。
    """
    out = tmp_path / "draft.json"
    _write_ledger(ledger_file, [_row(ROW_DEGRADED)])
    assert main(["--ledger", str(ledger_file), "--out", str(out)]) == 0
    d1 = json.loads(out.read_text(encoding="utf-8"))
    assert len(d1["cases"]) == 1 and d1["cases"][0]["expect"] is None

    # 人审补写期望值（模拟运维动作）
    human_expect = {"intent": "POLICY", "answerMustMention": "预售发货口径"}
    d1["cases"][0]["expect"] = human_expect
    out.write_text(json.dumps(d1, ensure_ascii=False, indent=2), encoding="utf-8")

    # 账本新加一笔**不同桶**的问题，再跑
    _write_ledger(ledger_file, [_row(ROW_DEGRADED), _row(ROW_GRAPH_ERR)])
    assert main(["--ledger", str(ledger_file), "--out", str(out)]) == 0
    d2 = json.loads(out.read_text(encoding="utf-8"))
    assert len(d2["cases"]) == 2, "合并语义：旧条目不许被覆盖掉"
    first = [c for c in d2["cases"] if c["sig"].startswith("turn-degraded")][0]
    assert first["expect"] == human_expect, "🔴 人已补写的期望值⛔ 不许被工具改回 null"
    assert [c["id"] for c in d2["cases"]] == sorted(c["id"] for c in d2["cases"]), "新案续号追加"
    assert len({c["id"] for c in d2["cases"]}) == 2, "id 不许撞号"

    # 同 sig 再跑一次（账本没新行）⇒ 草案不涨
    assert main(["--ledger", str(ledger_file), "--out", str(out)]) == 0
    d3 = json.loads(out.read_text(encoding="utf-8"))
    assert len(d3["cases"]) == 2, "同一桶重复 harvest ⛔ 不许重复立案"


def test_7_unreadable_existing_draft_aborts_and_keeps_both(ledger_file, tmp_path):
    """判据⑦（批212）：已有草案读不出 ⇒ **中止 rc=2**，⛔ 不许把它当"没有草案"整份盖掉，账本也不回写。

    这一格是上一轮的姊妹缺陷：合并语义一旦存在，"旧文件坏了"就变成**丢人审成果**的路径，
    处置必须与"草案写不出"同形（两半要么都成要么都不动）。
    """
    out = tmp_path / "draft.json"
    out.write_text("{坏掉的草案 no json\n", encoding="utf-8")
    before = out.read_text(encoding="utf-8")
    _write_ledger(ledger_file, [_row(ROW_DEGRADED)])
    ledger_before = ledger_file.read_text(encoding="utf-8")

    assert main(["--ledger", str(ledger_file), "--out", str(out)]) == 2
    assert out.read_text(encoding="utf-8") == before, "⛔ 坏草案不许被覆盖"
    assert ledger_file.read_text(encoding="utf-8") == ledger_before, "账本一个字不动"

    # 阳性对照：缺 cases 数组（能解析但形状不对）同样中止，不是"当成空草案继续跑"
    out.write_text(json.dumps({"version": 2, "note": "n"}, ensure_ascii=False), encoding="utf-8")
    assert main(["--ledger", str(ledger_file), "--out", str(out)]) == 2


if __name__ == "__main__":                     # noqa: 只给手工单跑用
    raise SystemExit(pytest.main([__file__, "-q"]))
