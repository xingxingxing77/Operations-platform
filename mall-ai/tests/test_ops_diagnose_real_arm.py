# -*- coding: utf-8 -*-
"""L2c 真模型臂的零服务判据（纯函数档；真 HTTP 冒烟另有真机台账，不在本文件）。

钉五件事（对应补课线 L2 §6.2/§7-9/-10 与 2026-10-26 冒烟读数）：
1. **冻结面**：模型/接口/单价版本/凭据在场/单发入出上限任一不成立 ⇒ `real_arm_violations` 拒发；
2. **硬闸常量**：¥5 / 120 次 / 入 8000 / 出 4000 / 冒烟闸 ¥1·20 次 —— 与总纲冻结值逐字相同；
3. **冒烟闸**：本档范围最坏费用与最多调用双双过线才放行；硬闸被越/违规清单非空都不放行；
4. **额度账**：RealArmCaps 预留→结算→越线抛（⛔ 先发后算）；实际结算大于预估算差额进账；
5. **记录器**：逐发记录输入 token 与 usage，异常路径也记（429/超时同样是发出去的尝试）。

2026-10-26 冒烟一手读数（真机，另一档）：4 次 HTTP / 实结 ¥0.0111；判停闸在 run FAILED 时出半表。
"""

from __future__ import annotations

import asyncio
import decimal
from dataclasses import dataclass
from types import SimpleNamespace

import pytest

from jobs import ops_diagnose_eval as ev
from jobs.ops_diagnose import estimate_call_cost_cny


def _frozen_settings(**over):
    """冻结面全成立的设置替身（L2 §7-9 那一档）。"""
    base = dict(
        llm_base_url="https://opencode.ai/zen/go/v1/",
        llm_model="deepseek-v4.1-flash",
        llm_api_key="runtime-only",
        ops_diag_max_input_tokens=8000,
        ops_diag_max_output_tokens=4000,
        ops_diag_price_per_1k_cny="0.0012",
        ops_diag_price_table_version="v1",
        ops_diag_fx_rate_version="v1",
    )
    base.update(over)
    return SimpleNamespace(**base)


# ---------------- ① 冻结面核对 ----------------

def test_frozen_settings_pass_with_trailing_slash_base_url():
    assert ev.real_arm_violations(_frozen_settings()) == []


@pytest.mark.parametrize("over, fragment", [
    (dict(llm_model="deepseek-v4.1"), "模型不是冻结的"),
    (dict(llm_base_url="https://api.other.com/v1"), "接口不是冻结的"),
    (dict(llm_api_key=""), "没有模型凭据"),
    (dict(ops_diag_max_output_tokens=5000), "单发输出上限"),
    (dict(ops_diag_max_input_tokens=0), "单发输入上限"),
    (dict(ops_diag_price_per_1k_cny="0"), "单价"),
    (dict(ops_diag_price_per_1k_cny="not-a-number"), "单价"),
    (dict(ops_diag_price_table_version=""), "价格表版本"),
    (dict(ops_diag_fx_rate_version=""), "换算率版本"),
])
def test_any_frozen_face_break_blocks_spend(over, fragment):
    problems = ev.real_arm_violations(_frozen_settings(**over))
    assert problems, f"{over} 应被拒发"
    assert any(fragment in p for p in problems), problems


# ---------------- ② 硬闸常量 = 总纲冻结值 ----------------

def test_hard_caps_match_frozen_contract():
    assert ev.FROZEN_MODEL == "deepseek-v4.1-flash"
    assert ev.FROZEN_BASE_URL == "https://opencode.ai/zen/go/v1"
    assert ev.TOTAL_MAX_COST_CNY == decimal.Decimal("5")
    assert ev.TOTAL_MAX_HTTP_CALLS == 120
    assert ev.TOTAL_MAX_INPUT_TOKENS == 8000
    assert ev.TOTAL_MAX_OUTPUT_TOKENS == 4000
    assert ev.SMOKE_MAX_WORST_COST_CNY == decimal.Decimal("1.00")
    assert ev.SMOKE_MAX_CALLS == 20


# ---------------- ③ 冒烟闸（纯函数） ----------------

def _dry(max_calls: int, worst_cost: str, *, violations=(), caps=None) -> dict:
    return {
        "single_case_max_calls": max_calls,
        "single_case_max_cost_cny": worst_cost,
        "hard_caps": caps if caps is not None else {
            "per_call_input_tokens": 8000, "per_call_output_tokens": 4000,
            "total_cost_cny": "5", "total_http_calls": 120},
        "real_arm_violations": list(violations),
    }


def test_smoke_gate_allows_within_thresholds_and_multiplies_by_scope():
    one = ev.smoke_gate(_dry(18, "0.1998"))
    assert one["allowed"] is True and one["problems"] == []
    assert one["scope_max_calls"] == 18
    assert decimal.Decimal(one["scope_worst_cost_cny"]) == decimal.Decimal("0.1998")


def test_smoke_gate_rejects_over_calls_cost_violations_and_hard_caps():
    over_calls = ev.smoke_gate(_dry(21, "0.1998"))
    assert over_calls["allowed"] is False
    assert any("最多调用数" in p for p in over_calls["problems"])

    over_cost = ev.smoke_gate(_dry(18, "1.0001"))
    assert over_cost["allowed"] is False
    assert any("最坏费用" in p for p in over_cost["problems"])

    with_violations = ev.smoke_gate(_dry(18, "0.1998", violations=["模型不是冻结的 step-3.5-flash"]))
    assert with_violations["allowed"] is False

    over_hard = ev.smoke_gate(_dry(18, "0.1998", caps={
        "per_call_input_tokens": 9000, "per_call_output_tokens": 4000,
        "total_cost_cny": "5", "total_http_calls": 120}))
    assert over_hard["allowed"] is False
    assert any("硬闸" in p for p in over_hard["problems"])


# ---------------- ④ 额度账（预留→结算→越线） ----------------

def test_caps_reserve_commit_and_exhaust():
    caps = ev.RealArmCaps()
    caps.reserve("case-1", calls=18, worst_cost=decimal.Decimal("0.1998"))
    snap = caps.snapshot()
    assert snap["open_calls"] == 18 and snap["headroom_calls"] == 120 - 18

    caps.commit("case-1", calls=4, actual_cost=decimal.Decimal("0.0111"))
    snap = caps.snapshot()
    assert snap["open_calls"] == 0
    assert snap["settled_calls"] == 4
    assert snap["settled_cost_cny"] == "0.0111"

    # 额度只在臂生命周期内累计：换 key 不重置（刻意的，无 reset）
    with pytest.raises(Exception) as exhausted:
        caps.reserve("case-2", calls=120, worst_cost=decimal.Decimal("5"))
    assert "EVAL_CAP_EXCEEDED" in str(exhausted.value) or "越出硬闸" in str(exhausted.value)


def test_caps_settles_actual_over_reserve_as_difference():
    caps = ev.RealArmCaps()
    caps.reserve("c", calls=10, worst_cost=decimal.Decimal("0.10"))
    # 实际结算大于预估：差额照样进账（⛔ 靠舍入少算）
    caps.commit("c", calls=12, actual_cost=decimal.Decimal("0.30"))
    snap = caps.snapshot()
    assert snap["settled_calls"] == 12
    assert decimal.Decimal(snap["settled_cost_cny"]) == decimal.Decimal("0.30")


def test_caps_commit_without_reserve_is_rejected():
    caps = ev.RealArmCaps()
    with pytest.raises(RuntimeError):
        caps.commit("ghost", calls=1, actual_cost=decimal.Decimal("0.01"))


# ---------------- ⑤ 逐发记录器（最内层） ----------------

def test_recording_executor_records_usage_and_input_tokens():
    sink: list = []
    usage = {"completion_tokens": 1200, "prompt_tokens": 560}
    calls = {"n": 0}

    async def executor(messages):
        calls["n"] += 1
        return "{\"tasks\":[]}"

    wrapped = ev._recording_executor(executor, lambda: usage if calls["n"] else None, sink)
    reply = asyncio.run(wrapped([{"role": "user", "content": "x" * 300}]))
    assert reply == "{\"tasks\":[]}"
    assert len(sink) == 1
    assert sink[0]["usage"]["completion_tokens"] == 1200
    assert sink[0]["error"] is None
    assert sink[0]["input_tokens"] >= 1   # 输入 token 逐发记录（口径见 _safe_input_tokens）


def test_recording_executor_records_failed_sends_too():
    sink: list = []

    async def executor(messages):
        raise TimeoutError("boom")

    wrapped = ev._recording_executor(executor, lambda: None, sink)
    with pytest.raises(TimeoutError):
        asyncio.run(wrapped([{"role": "user", "content": "y"}]))
    # 异常路径也要记：429/超时同样是"发出去了"的传输尝试，计入总额（§6.2）
    assert len(sink) == 1 and sink[0]["error"].startswith("TimeoutError")


# ---------------- 附：单发最坏费用与 BudgetGate 同算法 ----------------

def test_cost_per_call_matches_budget_gate_algorithm():
    s = _frozen_settings()
    assert ev._cost_per_call(s) == estimate_call_cost_cny(
        8000, 4000, price_per_1k_cny="0.0012")
