"""链上第 11 行（B1）的离线判据：**¥ 死闸 + 发数闸 + 每两天一次**。

口径：**先证明刹得住，再踩油门** —— 全部用假件（零请求、零容器、零真模型）。真模型那一步由规则文件里
的闸值兜底，本文件只证「越线就停」这件事本身有牙。
"""
import datetime
import json

import pytest

from app.cost import BudgetExceeded, LEDGER
from jobs.nightly_eval import (RC_BUDGET, due_to_run, estimate_run_cny, load_rules)


@pytest.fixture(autouse=True)
def _clean_ledger():
    """账本是模块级单例（D43 单进程口径）⇒ 每个判据前后都要复位，⛔ 别把闸带进别的用例。"""
    LEDGER.reset()
    LEDGER.configure()
    yield
    LEDGER.reset()
    LEDGER.configure()


def _arm(max_cny=0.6, max_calls_run=40, price_in=0.7, price_out=2.1):
    LEDGER.configure(max_cny=max_cny, max_calls_run=max_calls_run,
                     price_cny_per_1m_prompt=price_in, price_cny_per_1m_completion=price_out)


USAGE = {"prompt_tokens": 2000, "completion_tokens": 2000, "total_tokens": 4000}


# --------------------------------------------------------------------------------------
# 一、¥ 闸：记账那一刻越线就 raise（只 raise，⛔ 不 exit）
# --------------------------------------------------------------------------------------
def test_cny_cap_raises_at_record_time():
    _arm(max_cny=0.001)                              # 2000/2000 tokens 单发 ≈ CNY0.0056 > 0.001
    with pytest.raises(BudgetExceeded) as ei:
        LEDGER.record("chat", USAGE)
    assert ei.value.spent_cny > 0.001
    assert "上限" in ei.value.reason
    assert LEDGER.spent_cny == pytest.approx(2000 * 0.7 / 1e6 + 2000 * 2.1 / 1e6)


def test_allow_next_projects_the_next_call_before_it_is_made():
    _arm(max_cny=0.001)
    ok, why = LEDGER.allow_next(prompt_chars=2000, max_tokens=2000)
    assert ok is False and "投影" in why
    assert LEDGER.total_calls() == 0                # 纯读：闸不放行也**没有**产生任何调用


def test_zero_price_makes_the_money_gate_a_no_op():
    """🔴 只给上限不配单价 ⇒ 金额恒 0 = 没闸（**假绿**）。这条钉住那个坑，防止有人把单价删了还当闸在。"""
    _arm(max_cny=0.001, price_in=0.0, price_out=0.0)
    for _ in range(5):
        LEDGER.record("chat", USAGE)                 # ⛔ 不抛：因为折算出来永远是 0
    assert LEDGER.spent_cny == 0.0


# --------------------------------------------------------------------------------------
# 二、发数闸：停在首 token 前 usage 不回填 ⇒ 只靠金额会漏计，所以发数独立设限
# --------------------------------------------------------------------------------------
def test_call_cap_stops_even_when_usage_never_comes_back():
    _arm(max_cny=0.0, max_calls_run=2)               # 关金额、只留发数
    LEDGER.record("chat", None)                      # 停在首 token 前（usage 不回填）
    LEDGER.record("chat", None)
    ok, why = LEDGER.allow_next(10, 10)
    assert ok is False and "发数" in why
    assert LEDGER.total_calls() == 2                 # **算两发**，哪怕 spent 还是 0
    assert LEDGER.spent_cny == 0.0                   # 🔴 账上 0 ≠ 没花钱


# --------------------------------------------------------------------------------------
# 三、假件跑一次：越线即停，且**后续不再发**（这就是「假件跑一次超闸即停」）
# --------------------------------------------------------------------------------------
def test_fake_run_stops_at_the_crossing_and_issues_nothing_after():
    _arm(max_cny=0.02, max_calls_run=1000)           # 单发 ≈ 0.0056 ⇒ 第 4 发**发前估**就把它挡下
    calls, stopped = 0, ""
    try:
        for _ in range(100):
            ok, why = LEDGER.allow_next(2000, 2000)
            if not ok:
                stopped = why
                break
            calls += 1
            LEDGER.record("chat", USAGE)
    except BudgetExceeded as exc:
        stopped = exc.reason
    assert calls == 3, f"应在第 4 发被发前估挡下（前三发已花 0.0168），实发 {calls}"
    assert stopped and "投影" in stopped
    assert calls < 100                               # ⛔ 100 次循环没有被跑满 = 真刹住了


def test_positive_control_gate_off_by_default_never_raises():
    """阳性对照：闸没配（默认 0）时，同样的超大量调用**不抛** ⇒ 上面那些 raise 确实是闸给的，不是记账本身会炸。"""
    LEDGER.configure()
    for _ in range(10):
        LEDGER.record("chat", USAGE)
    assert LEDGER.spent_cny == 0.0 and LEDGER.total_calls() == 10


# --------------------------------------------------------------------------------------
# 四、「每两天一次」节流（纯函数）
# --------------------------------------------------------------------------------------
def test_due_to_run_is_false_within_two_days():
    now = datetime.datetime(2026, 10, 11, 15, 0, 0)
    last = (now - datetime.timedelta(hours=47)).isoformat(timespec="seconds")
    ok, why = due_to_run(last, 48, now=now)
    assert ok is False and "每两天一次" in why


def test_due_to_run_is_true_after_two_days():
    now = datetime.datetime(2026, 10, 11, 15, 0, 0)
    last = (now - datetime.timedelta(hours=49)).isoformat(timespec="seconds")
    ok, why = due_to_run(last, 48, now=now)
    assert ok is True and "放行" in why


def test_due_to_run_fails_open_on_missing_or_bad_record():
    assert due_to_run(None, 48)[0] is True                      # 无记录 ⇒ 放行
    assert due_to_run("不是时间", 48)[0] is True                 # 坏记录 ⇒ 放行（⛔ 不永久卡死）


# --------------------------------------------------------------------------------------
# 五、发前估 与 规则文件
# --------------------------------------------------------------------------------------
def test_estimate_counts_two_calls_per_smoke_case_and_one_per_structured_case():
    smoke = [type("C", (), {"prompt": "x" * 100})()]
    structured = [type("C", (), {"prompt": "y" * 100})()]
    est = estimate_run_cny(smoke, structured, answer_max_tokens=2000, judge_max_tokens=2000,
                           estimate=lambda chars, mt: (chars + mt) / 1_000_000)
    # 自然语言段两条调用（700+2000 与 700+2000） + 结构化段一条（700+2000）
    assert est == pytest.approx((2700 + 2700 + 2700) / 1_000_000)


def test_load_rules_reads_a_file_and_defaults_missing_keys(tmp_path):
    f = tmp_path / "r.json"
    f.write_text(json.dumps({"every_hours": 24, "max_cny_per_run": 1.5}), encoding="utf-8")
    rules = load_rules(str(f))
    assert rules.every_hours == 24 and rules.max_cny_per_run == 1.5
    assert rules.max_calls_per_run == 40             # 缺键走缺省


def test_repo_rules_file_parses_and_sets_48h(tmp_path):
    """仓里那份规则文件必须能读、且「每两天一次」就写在这里（⛔ 别在别处再写一份数字）。"""
    rules = load_rules("nightly_rules.json")
    assert rules.every_hours == 48
    assert rules.max_cny_per_run > 0 and rules.max_calls_per_run > 0
    assert rules.price_cny_per_1m_prompt > 0 and rules.price_cny_per_1m_completion > 0


def test_rc_budget_code_is_distinct():
    assert RC_BUDGET == 4 and RC_BUDGET not in (0, 1, 3)
