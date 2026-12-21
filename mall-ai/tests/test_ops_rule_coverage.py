# -*- coding: utf-8 -*-
"""P4-4 规则覆盖闸：每条登记规则有数据源、有负责人、SQL 只读；缺口 4 的「无场景对账动作」钉成登记事实。

这是跨层静态闸（默认 pytest 跑，不连库、不起容器），补 test_ops_detect.py 已有闸（冻结规则 id 清单 /
impl_ref 非空 / 占位符与 params 对齐 / 别名指向）之后剩下的三格：

- owner（负责人）：P4-4 起每条规则必须可寻址；默认 mall-ai 自研自维，换负责方在 Rule 构造处显式写；
- SQL 只读形状：source=sql 的取数必须以 SELECT 开头、不含任何写词——检测器连的是 ops_reader，
  这里再钉一层形状，防「借加字段顺手塞写语句」；
- 缺口 4 登记事实：reconcile_order_stock_delta / reconcile_coupon_quota 有执行器/验证器但刻意无检测
  规则/场景映射（原交易全链路台账 13 §3 第 4 条裁定为设计如此，人工经 repair-plans API 发起）。谁要是给它们
  挂了场景，这条闸当场红——提示先把台账这格改成已关闭再动。
"""

from __future__ import annotations

import re

from app import ops_actions, ops_rules, ops_scenarios

#: 判定 SQL 只读形状用的写词黑名单（大写整词匹配）。
_WRITE_WORDS = frozenset({"INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "CREATE", "TRUNCATE", "REPLACE", "MERGE"})

#: 缺口 4（原交易全链路台账 13 §3 第 4 条）：有执行器/验证器但刻意无场景映射的两条对账动作。
_RECONCILE_ACTIONS_WITHOUT_SCENARIO = frozenset({"reconcile_order_stock_delta", "reconcile_coupon_quota"})


def test_every_rule_has_owner_and_source():
    """每条规则 owner 非空、source 在四种合法取值内；source=sql 时取数语句必填。"""
    for rule in ops_rules.RULES:
        assert rule.owner, f"{rule.rule_id} 缺负责人（P4-4：规则必须可寻址，构造处显式写 owner）"
        assert rule.source in {"sql", "http", "metric", "alias", "needs_grant"}, \
            f"{rule.rule_id} source={rule.source!r} 不在合法取值内"
        if rule.source == "sql":
            assert rule.sql and rule.sql.strip(), f"{rule.rule_id} source=sql 但取数语句为空"
        if rule.source == "alias":
            assert rule.alias_of, f"{rule.rule_id} source=alias 但没指向承载规则"


def test_sql_sources_are_readonly_shape():
    """source=sql 的取数必须只读：SELECT 开头、无写词（ops_reader 授权面之外再钉一层形状）。"""
    for rule in ops_rules.RULES:
        if rule.source != "sql":
            continue
        statement = rule.sql.strip().lstrip("(").strip()
        assert statement.upper().startswith("SELECT"), \
            f"{rule.rule_id} 取数不是 SELECT 开头（只读形状闸）"
        # \b 整词匹配：create_time/delete_status 这类列名不误报（下划线是词字符，截断词边界）
        leaked = {w for w in _WRITE_WORDS if re.search(rf"\b{w}\b", statement.upper())}
        assert not leaked, f"{rule.rule_id} 只读取数里混进写词 {sorted(leaked)}（检测器连 ops_reader，本就不许写）"


def test_reconcile_actions_stay_deliberately_scenarioless():
    """缺口 4 钉闸：两条对账动作保持「无检测规则/场景映射」的登记事实（原交易全链路台账 13 §3 第 4 条）。

    它们是纯对账动作（reconcile），触发方是人工经 repair-plans API 发起；设计上没有自动检测场景。
    若未来要给它们挂场景，先把 原交易全链路台账 13 这格从「设计如此」改成已关闭，再来改这条断言。
    """
    draftable = ops_actions.draftable_action_names()
    assert _RECONCILE_ACTIONS_WITHOUT_SCENARIO <= set(draftable), \
        "这两条对账动作应当是 enabled 可执行（有执行器/验证器），若被下架请先改台账再动本闸"

    refs_in_scenarios = {ref for spec in ops_scenarios.SCENARIOS for ref in spec.planner_action_refs}
    leaked = _RECONCILE_ACTIONS_WITHOUT_SCENARIO & refs_in_scenarios
    assert not leaked, \
        f"{sorted(leaked)} 出现在场景正白名单里——原交易全链路台账 13 §3 第 4 条登记的是「刻意无场景」，" \
        "挂场景是行为变更：先回台账拍板再改本闸"
