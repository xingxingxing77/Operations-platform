# -*- coding: utf-8 -*-
"""L1b 阶段注册与时间线推导判据。

覆盖点（每条都对应 L1 卡 §4 的一句硬要求）：
- 注册表自检：编码唯一、前置存在、无环、两条流都有覆盖；
- 耗时：相邻阶段差值；缺端回 None；倒挂标 clock_anomaly 且同样回 None（⛔ 补零/负耗时）；
- 缺证 vs 不适用：没记 = unknown（缺证清单非空）；显式 not_applicable 不算缺证；
- 失败/被拒也是已观察到的阶段（⛔ 被当成"没发生过"）。
"""

from __future__ import annotations

import pytest

from app import ops_stages


def _fact(stage: str, occurred: str | None, state: str = "succeeded", **extra):
    row = {"stage_code": stage, "state": state, "occurred_at": occurred}
    row.update(extra)
    return row


def test_registry_self_check_passes():
    ops_stages.validate_registry()


def test_both_flow_kinds_have_coverage():
    normal = {s.stage_code for s in ops_stages.stages_for("normal")}
    seckill = {s.stage_code for s in ops_stages.stages_for("seckill")}
    assert "submit" in normal and "submit" in seckill
    assert "payment_posted" in normal and "payment_posted" in seckill
    assert normal == seckill          # 当前注册表两种流覆盖同一组阶段（差异在事实来源，不在阶段集合）


def test_duplicate_stage_code_is_rejected():
    bad = list(ops_stages.STAGE_REGISTRY) + [ops_stages.STAGE_REGISTRY[0]]
    with pytest.raises(ops_stages.StageRegistryError):
        ops_stages.validate_registry(bad)


def test_cycle_is_rejected():
    base = ops_stages.STAGE_REGISTRY[0]
    cycled = [
        ops_stages.StageSpec(base.stage_code, "v1", "both", "order", ("later",), ("x",), ("y",), "t", "s"),
        ops_stages.StageSpec("later", "v1", "both", "order", (base.stage_code,), ("x",), ("y",), "t", "s"),
    ]
    with pytest.raises(ops_stages.StageRegistryError):
        ops_stages.validate_registry(cycled)


def test_durations_and_missing_stages():
    facts = [
        _fact("submit", "2026-10-24T10:00:00"),
        _fact("payment_posted", "2026-10-24T10:00:30"),
    ]
    timeline = ops_stages.derive_timeline(facts, "normal")
    by_code = {stage.stage_code: stage for stage in timeline.stages}
    assert by_code["submit"].duration_seconds == 30
    assert by_code["payment_posted"].duration_seconds is None   # 没有下一阶段 ⇒ 缺端
    assert by_code["stock_reserve"].unknown is True              # 没记 ⇒ 缺证，不是 0 秒
    assert by_code["stock_reserve"].missing_evidence             # 必需证据清单随行
    assert "stock_reserve" in timeline.missing_stages


def test_clock_anomaly_does_not_produce_negative_duration():
    # 记录顺序（observed_at）正常，但第二阶段的业务时钟比第一阶段早 ⇒ 倒挂
    facts = [
        _fact("submit", "2026-10-24T10:01:00", observed_at="2026-10-24 10:01:01"),
        _fact("stock_reserve", "2026-10-24T10:00:59", observed_at="2026-10-24 10:01:02"),
    ]
    timeline = ops_stages.derive_timeline(facts, "normal")
    by_code = {stage.stage_code: stage for stage in timeline.stages}
    assert by_code["submit"].clock_anomaly is True
    assert by_code["submit"].duration_seconds is None
    assert "submit" in timeline.anomalies


def test_not_applicable_is_not_missing():
    facts = [
        _fact("submit", "2026-10-24T10:00:00"),
        _fact("coupon_hold", "2026-10-24T10:00:00", state="not_applicable"),
    ]
    timeline = ops_stages.derive_timeline(facts, "normal")
    by_code = {stage.stage_code: stage for stage in timeline.stages}
    assert by_code["coupon_hold"].present is True
    assert by_code["coupon_hold"].state == "not_applicable"
    assert by_code["coupon_hold"].unknown is False


def test_rejected_and_failed_are_observed_not_missing():
    facts = [
        _fact("submit", "2026-10-24T10:00:00"),
        _fact("payment_callback", "2026-10-24T10:05:00", state="rejected"),
    ]
    timeline = ops_stages.derive_timeline(facts, "normal")
    by_code = {stage.stage_code: stage for stage in timeline.stages}
    assert by_code["payment_callback"].present is True
    assert by_code["payment_callback"].state == "rejected"
    assert by_code["payment_callback"].missing_evidence == ()


def test_latest_success_wins_over_earlier_rejection():
    facts = [
        _fact("cancel", "2026-10-24T10:00:00", state="rejected"),
        _fact("cancel", "2026-10-24T10:10:00", state="succeeded"),
    ]
    timeline = ops_stages.derive_timeline(facts, "normal")
    cancel = next(stage for stage in timeline.stages if stage.stage_code == "cancel")
    assert cancel.state == "succeeded"


def test_unknown_flow_kind_is_rejected():
    with pytest.raises(ValueError):
        ops_stages.stages_for("b2b")
