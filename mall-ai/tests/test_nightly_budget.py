"""夜间评测任务（jobs/nightly_eval.py）成本护栏的离线测试：金额上限、调用次数上限、每两天一次的运行间隔。

测试思路：先验证限制能生效，再验证放行条件。全部用模拟数据（零请求、零容器、不调用真实模型），
只证明"超限即停"这件事本身有效；实际模型调用的成本由规则文件中的限额值兜底。
"""
import datetime
import json

import pytest

from app.cost import BudgetExceeded, LEDGER
from jobs.nightly_eval import (RC_BUDGET, due_to_run, estimate_run_cny, load_rules)


@pytest.fixture(autouse=True)
def _clean_ledger():
    """账本是模块级单例、进程内全局共享 ⇒ 每个测试前后都要复位，避免限额状态泄漏到其他用例。"""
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
# 一、金额上限：记账时超限即抛异常（只 raise，不退出进程）
# --------------------------------------------------------------------------------------
def test_cny_cap_raises_at_record_time():
    _arm(max_cny=0.001)                              # 2000/2000 tokens 单次调用 ≈ 0.0056 元 > 0.001
    with pytest.raises(BudgetExceeded) as ei:
        LEDGER.record("chat", USAGE)
    assert ei.value.spent_cny > 0.001
    assert "上限" in ei.value.reason
    assert LEDGER.spent_cny == pytest.approx(2000 * 0.7 / 1e6 + 2000 * 2.1 / 1e6)


def test_allow_next_projects_the_next_call_before_it_is_made():
    _arm(max_cny=0.001)
    ok, why = LEDGER.allow_next(prompt_chars=2000, max_tokens=2000)
    assert ok is False and "投影" in why
    assert LEDGER.total_calls() == 0                # allow_next 是纯读操作：不放行也不会产生任何调用


def test_zero_price_makes_the_money_gate_a_no_op():
    """只配金额上限、不配单价 ⇒ 花费恒按 0 计，等于没有金额限制。这条测试钉住这个坑：删掉单价不等于限制还在生效。"""
    _arm(max_cny=0.001, price_in=0.0, price_out=0.0)
    for _ in range(5):
        LEDGER.record("chat", USAGE)                 # 不抛异常：折算金额永远是 0
    assert LEDGER.spent_cny == 0.0


# --------------------------------------------------------------------------------------
# 二、调用次数上限：调用在收到首 token 前中断时 usage 不会回填，仅靠金额统计会漏计，所以次数要独立限制
# --------------------------------------------------------------------------------------
def test_call_cap_stops_even_when_usage_never_comes_back():
    _arm(max_cny=0.0, max_calls_run=2)               # 关闭金额限制，只留调用次数限制
    LEDGER.record("chat", None)                      # 调用在收到首 token 前中断（usage 未回填）
    LEDGER.record("chat", None)
    ok, why = LEDGER.allow_next(10, 10)
    assert ok is False and "发数" in why
    assert LEDGER.total_calls() == 2                 # 已中断的调用也计入次数，哪怕 spent 仍是 0
    assert LEDGER.spent_cny == 0.0                   # 账面上是 0，不代表没有发生过调用


# --------------------------------------------------------------------------------------
# 三、模拟跑一次完整流程：超限即停，之后的调用不再发出
# --------------------------------------------------------------------------------------
def test_fake_run_stops_at_the_crossing_and_issues_nothing_after():
    _arm(max_cny=0.02, max_calls_run=1000)           # 单次调用 ≈ 0.0056 元 ⇒ 第 4 次在发前估算时被挡下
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
    assert calls < 100                               # 循环没有跑满 100 次 = 限制确实起了作用


def test_positive_control_gate_off_by_default_never_raises():
    """对照用例：限额未配置（默认 0 = 不限制）时，同样大量的调用不抛异常 ⇒ 前面的 raise 确实来自限额判断，而不是记账本身会出错。"""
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
    assert due_to_run(None, 48)[0] is True                      # 没有记录 ⇒ 放行
    assert due_to_run("不是时间", 48)[0] is True                 # 记录损坏也放行，避免任务被永久卡住


# --------------------------------------------------------------------------------------
# 五、调用前的成本估算 与 规则文件
# --------------------------------------------------------------------------------------
def test_estimate_counts_two_calls_per_smoke_case_and_one_per_structured_case():
    smoke = [type("C", (), {"prompt": "x" * 100})()]
    structured = [type("C", (), {"prompt": "y" * 100})()]
    est = estimate_run_cny(smoke, structured, answer_max_tokens=2000, judge_max_tokens=2000,
                           estimate=lambda chars, mt: (chars + mt) / 1_000_000)
    # 自然语言用例每次两条调用（提问 + 评审），结构化用例每次一条
    assert est == pytest.approx((2700 + 2700 + 2700) / 1_000_000)


def test_load_rules_reads_a_file_and_defaults_missing_keys(tmp_path):
    f = tmp_path / "r.json"
    f.write_text(json.dumps({"every_hours": 24, "max_cny_per_run": 1.5}), encoding="utf-8")
    rules = load_rules(str(f))
    assert rules.every_hours == 24 and rules.max_cny_per_run == 1.5
    assert rules.max_calls_per_run == 40             # 缺失的键取默认值


def test_repo_rules_file_parses_and_sets_48h(tmp_path):
    """仓库里的 nightly_rules.json 必须可解析，且"每两天一次"等限额只写在这份文件里（不要在代码或其他文件重复配置）。"""
    rules = load_rules("nightly_rules.json")
    assert rules.every_hours == 48
    assert rules.max_cny_per_run > 0 and rules.max_calls_per_run > 0
    assert rules.price_cny_per_1m_prompt > 0 and rules.price_cny_per_1m_completion > 0


def test_rc_budget_code_is_distinct():
    assert RC_BUDGET == 4 and RC_BUDGET not in (0, 1, 3)
