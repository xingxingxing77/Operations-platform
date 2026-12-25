# -*- coding: utf-8 -*-
"""P1-4 动作就绪 CI：enabled 且非只读的动作必须有执行器、验证器和产品入口。

这是跨层静态闸（默认 pytest 跑，不连库、不起容器）：
- 执行器/验证器从 Java 源码的 `map.put(ACTION_*)` 解析（与 `ActionRegistry` 启动校验互补）；
- 产品入口 = Agent 场景正白名单 ∪ 人工建计划 API（P1-1，通用接受 enabled 非只读动作）；
- 只读旗标（4 条 `flag_*`）是检测能力，不是修复动作：不得进规划白名单，也不要求执行器。
"""

from __future__ import annotations

import re
from pathlib import Path

from app import ops_actions, ops_scenarios

ROOT = Path(__file__).resolve().parents[2]
GATEWAY = ROOT / "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairGateway.java"
VERIFIER = ROOT / "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairVerifier.java"
PLAN_CONTROLLER = ROOT / "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanController.java"
AI_ROUTES = ROOT / "mall-ai/app/routes_ops.py"

READONLY_FLAGS = {"flag_stale_unshipped", "flag_refund_amount_mismatch",
                  "flag_low_stock", "flag_return_refund_mismatch"}


def _java_action_map(path: Path) -> set[str]:
    src = path.read_text(encoding="utf-8")
    consts = dict(re.findall(r'static final String (ACTION_[A-Z0-9_]+)\s*=\s*"([^"]+)"', src))
    keys = re.findall(r"map\.put\((ACTION_[A-Z0-9_]+)", src)
    return {consts[key] for key in keys if key in consts}


def _action_sets():
    actions = ops_actions.load_actions()
    enabled = {str(a["action_id"]) for a in actions if a.get("enabled") is True}
    readonly = {str(a["action_id"]) for a in actions if str(a.get("status") or "") == "readonly"}
    return enabled, readonly, enabled - readonly


def test_every_enabled_executable_action_has_executor_verifier_and_entry():
    _, readonly, executable = _action_sets()
    gateway = _java_action_map(GATEWAY)
    verifier = _java_action_map(VERIFIER)

    # 执行器/验证器集合必须与“enabled 且非只读”的动作逐字相等：多一枚孤儿实现或少一枚都红。
    assert executable == gateway == verifier

    planner = {a for spec in ops_scenarios.SCENARIOS for a in spec.planner_action_refs}
    assert planner <= executable, f"规划白名单含不可执行动作：{sorted(planner - executable)}"
    assert not (planner & readonly), f"只读旗标进了规划白名单：{sorted(planner & readonly)}"

    manual_api = (
        "/incidents/{incidentNo}/repair-plans" in PLAN_CONTROLLER.read_text(encoding="utf-8")
        and "/ops/repair-plans/draft" in AI_ROUTES.read_text(encoding="utf-8")
    )
    assert manual_api, "人工建计划入口缺失（P1-1 契约）"
    assert executable, "enabled 可执行动作集为空"
    for action_id in sorted(executable):
        assert action_id in planner or manual_api, f"{action_id} 没有产品入口"


def test_readonly_flags_are_detection_only_not_repairs():
    enabled, readonly, _ = _action_sets()
    assert readonly == READONLY_FLAGS
    assert readonly <= enabled
    assert not (readonly & _java_action_map(GATEWAY))
    assert not (readonly & _java_action_map(VERIFIER))
    planner = {a for spec in ops_scenarios.SCENARIOS for a in spec.planner_action_refs}
    assert not (planner & readonly)
