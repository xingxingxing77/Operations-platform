# -*- coding: utf-8 -*-
"""P6-4 活体 16 案矩阵闸（纯静态，不连 DB/服务）：16 案 = 13 可修 + 3 NONE，号段唯一且稳定。"""
from __future__ import annotations

from jobs.ops_live16 import ACTIONABLE, NONE_CASES, THRESHOLD, build_cases


def test_matrix_is_16_cases_with_13_repair_and_3_none():
    cases = build_cases()
    assert len(cases) == 16
    assert sum(1 for c in cases if c["expect"] == "repair") == 13
    assert sum(1 for c in cases if c["expect"] == "none") == 3
    assert THRESHOLD == 13  # 80% 向上取整；改阈值必须改这条闸


def test_case_ids_orders_and_sns_are_unique_and_in_the_test_range():
    cases = build_cases()
    assert len({c["case_id"] for c in cases}) == 16
    assert len({c["order_id"] for c in cases}) == 16
    assert len({c["order_sn"] for c in cases}) == 16
    assert all(990_641_001 <= c["order_id"] <= 990_641_016 for c in cases)
    assert all(c["order_sn"].startswith("P64-LIVE-") for c in cases)


def test_scenarios_come_from_the_frozen_live_sets():
    cases = build_cases()
    repair_scenarios = {s for s, _ in ACTIONABLE}
    none_scenarios = {s for s, _ in NONE_CASES}
    for c in cases:
        if c["expect"] == "repair":
            assert c["scenario"] in repair_scenarios
            assert c["scenario"].startswith("A_") or c["scenario"].startswith("B1_")
        else:
            assert c["scenario"] in none_scenarios
    assert repair_scenarios.isdisjoint(none_scenarios)
