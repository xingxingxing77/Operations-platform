# -*- coding: utf-8 -*-
"""P6-3 补偿覆盖闸：每条动作必须登记处置；可执行动作必须有人工 runbook 或注册逆操作。

这是跨层静态闸（默认 pytest 跑，不连库、不起容器）：
- 覆盖：actions.yaml 的 20 条动作与 compensation-ledger.yaml 逐条对齐，双向都不许漏；
- 可执行面：enabled 且非 readonly 的 14 条动作不允许 `not_applicable`，必须有 runbook 或逆操作；
- 逆操作：登记为目标动作时必须已注册、enabled、非 readonly，且不能指向自己；
- 人工面：`manual` 必须有 `compensation-runbook.md#<action_id>` 且 runbook 真有同名小节；
- 形状：disposition/retry_safe/reason 三格齐全，脏值直接红。

谁新增/改名动作，谁就要同步台账与 runbook；这条闸防「顺手加动作没有补偿处置」。
"""

from __future__ import annotations

import copy
import re

import yaml

from app.ops_actions import resolve_actions_path

#: 当前注册表规模（原交易全链路台账 13 P0-1 盘点）：20 条动作，其中 14 条可执行。
_EXPECTED_TOTAL = 20
_EXPECTED_EXECUTABLE = 14

_OPS_DIR = resolve_actions_path().parent
_LEDGER_PATH = _OPS_DIR / "compensation-ledger.yaml"
_RUNBOOK_PATH = _OPS_DIR / "compensation-runbook.md"

_DISPOSITIONS = frozenset({"inverse_action", "manual", "not_applicable"})

#: R6a 方案 A：机器可读的可逆性分类（不关闭缺口，只防误读）。
_INVERSE_KINDS = frozenset({"none", "recompute_idempotent", "manual"})


def _load():
    actions_doc = yaml.safe_load(resolve_actions_path().read_text(encoding="utf-8"))
    ledger_doc = yaml.safe_load(_LEDGER_PATH.read_text(encoding="utf-8"))
    runbook = _RUNBOOK_PATH.read_text(encoding="utf-8")
    return list(actions_doc["actions"]), ledger_doc, runbook


def _is_executable(action: dict) -> bool:
    return action.get("enabled") is True and str(action.get("status") or "") != "readonly"


def _runbook_headings(runbook: str) -> set[str]:
    return set(re.findall(r"^##\s+([a-z][a-z0-9_]+)\s*$", runbook, re.M))


def _validate(actions: list[dict], ledger: dict, runbook: str) -> list[str]:
    """纯校验：返回人读错误清单；空清单 = 过闸。"""
    errors: list[str] = []
    if ledger.get("version") != 1:
        errors.append(f"台账 version 必须是 1，实际 {ledger.get('version')!r}")
    rows = ledger.get("actions")
    if not isinstance(rows, list) or not rows:
        return errors + ["台账 actions 必须是非空列表"]

    by_action = {str(a.get("action_id")): a for a in actions}
    by_row: dict[str, dict] = {}
    for index, row in enumerate(rows, start=1):
        if not isinstance(row, dict):
            errors.append(f"第 {index} 行不是映射")
            continue
        action_id = str(row.get("action_id") or "").strip()
        if not action_id:
            errors.append(f"第 {index} 行缺 action_id")
            continue
        if action_id in by_row:
            errors.append(f"台账重复登记：{action_id}")
            continue
        by_row[action_id] = row

    missing = sorted(set(by_action) - set(by_row))
    unknown = sorted(set(by_row) - set(by_action))
    if missing:
        errors.append(f"台账漏登记动作：{missing}")
    if unknown:
        errors.append(f"台账出现未注册动作：{unknown}")

    headings = _runbook_headings(runbook)
    for action_id, action in sorted(by_action.items()):
        row = by_row.get(action_id)
        if row is None:
            continue
        disposition = row.get("disposition")
        if disposition not in _DISPOSITIONS:
            errors.append(f"{action_id} disposition={disposition!r} 不在 {sorted(_DISPOSITIONS)}")
            continue
        if not isinstance(row.get("retry_safe"), bool):
            errors.append(f"{action_id} retry_safe 必须是布尔")
        if not str(row.get("reason") or "").strip():
            errors.append(f"{action_id} reason 不能为空")
        inverse_kind = row.get("inverse_kind")
        if inverse_kind not in _INVERSE_KINDS:
            errors.append(f"{action_id} inverse_kind={inverse_kind!r} 不在 {sorted(_INVERSE_KINDS)}")
        elif disposition == "inverse_action" and inverse_kind != "none":
            errors.append(f"{action_id} disposition=inverse_action 时 inverse_kind 必须是 none")

        executable = _is_executable(action)
        if disposition == "not_applicable":
            if executable:
                errors.append(f"{action_id} 是可执行动作，不得登记 not_applicable")
            elif action.get("enabled") is True and str(action.get("status") or "") != "readonly":
                errors.append(f"{action_id} 既非只读也未启用，处置不明确")
            continue

        expected_ref = f"compensation-runbook.md#{action_id}"
        if str(row.get("runbook_ref") or "") != expected_ref:
            errors.append(f"{action_id} runbook_ref 必须是 {expected_ref}")
        if action_id not in headings:
            errors.append(f"{action_id} 在 compensation-runbook.md 里没有同名小节")

        if disposition == "inverse_action":
            target = str(row.get("inverse_action") or "").strip()
            if not target:
                errors.append(f"{action_id} disposition=inverse_action 但缺 inverse_action")
            elif target == action_id:
                errors.append(f"{action_id} 不能把自身登记为逆操作")
            elif target not in by_action:
                errors.append(f"{action_id} 的逆操作未注册：{target}")
            else:
                target_action = by_action[target]
                if target_action.get("enabled") is not True:
                    errors.append(f"{action_id} 的逆操作未启用：{target}")
                if str(target_action.get("status") or "") == "readonly":
                    errors.append(f"{action_id} 的逆操作是只读动作：{target}")
        elif disposition == "manual":
            if not executable:
                errors.append(f"{action_id} 不是可执行动作，应登记 not_applicable 而不是 manual")

    return errors


def test_compensation_ledger_covers_every_action():
    actions, ledger, runbook = _load()
    assert _validate(actions, ledger, runbook) == []
    assert len(actions) == _EXPECTED_TOTAL, f"注册表动作数变了（{len(actions)}），先同步台账与条数闸"
    executable = [a for a in actions if _is_executable(a)]
    assert len(executable) == _EXPECTED_EXECUTABLE, \
        f"可执行动作数变了（{len(executable)}），先同步台账与条数闸"
    # 现状是登记事实：0 条注册逆操作，14 条全部转人工（T3 仍为纸面）。
    assert {r["disposition"] for r in ledger["actions"]} == {"manual", "not_applicable"}
    # R6a 方案 A：分类字段在位，但缺口仍 OPEN（0 条自动逆操作）。
    assert all(r["inverse_kind"] in _INVERSE_KINDS for r in ledger["actions"])
    assert sum(1 for r in ledger["actions"] if r["disposition"] == "inverse_action") == 0
    assert sum(1 for r in ledger["actions"] if r["inverse_kind"] == "recompute_idempotent") == 5


def test_inverse_kind_rejects_unknown_value():
    """变异刀：把可逆性分类写成未知值 ⇒ 闸必须红。"""
    actions, ledger, runbook = _load()
    broken = copy.deepcopy(ledger)
    for row in broken["actions"]:
        if row["action_id"] == "close_paid_order":
            row["inverse_kind"] = "auto_rollback"
    errors = _validate(actions, broken, runbook)
    assert any("close_paid_order" in e and "inverse_kind" in e for e in errors), errors


def test_missing_action_row_is_red():
    actions, ledger, runbook = _load()
    broken = copy.deepcopy(ledger)
    broken["actions"] = [r for r in broken["actions"] if r["action_id"] != "close_paid_order"]
    errors = _validate(actions, broken, runbook)
    assert any("close_paid_order" in e and "漏登记" in e for e in errors), errors


def test_executable_action_cannot_be_not_applicable():
    actions, ledger, runbook = _load()
    broken = copy.deepcopy(ledger)
    for row in broken["actions"]:
        if row["action_id"] == "close_paid_order":
            row["disposition"] = "not_applicable"
    errors = _validate(actions, broken, runbook)
    assert any("close_paid_order" in e and "不得登记 not_applicable" in e for e in errors), errors


def test_inverse_action_must_be_registered_and_enabled():
    actions, ledger, runbook = _load()
    broken = copy.deepcopy(ledger)
    for row in broken["actions"]:
        if row["action_id"] == "close_paid_order":
            row["disposition"] = "inverse_action"
            row["inverse_action"] = "not_a_registered_action"
    errors = _validate(actions, broken, runbook)
    assert any("逆操作未注册" in e for e in errors), errors


def test_manual_action_requires_runbook_heading():
    actions, ledger, _ = _load()
    runbook = _RUNBOOK_PATH.read_text(encoding="utf-8").replace("## close_paid_order", "## 已删的小节")
    errors = _validate(actions, ledger, runbook)
    assert any("close_paid_order" in e and "没有同名小节" in e for e in errors), errors


def test_unknown_ledger_row_is_red():
    actions, ledger, runbook = _load()
    broken = copy.deepcopy(ledger)
    broken["actions"].append({"action_id": "ghost_action", "disposition": "manual",
                              "retry_safe": False, "runbook_ref": "compensation-runbook.md#ghost_action",
                              "reason": "不存在"})
    errors = _validate(actions, broken, runbook)
    assert any("未注册动作" in e and "ghost_action" in e for e in errors), errors
