"""成本分账与告警的测试，全部离线可跑。

三条规则各有一条检查：
1. 按能力分别累加，互不污染；
2. 没有 usage 的调用要单独计数（`calls` 与 `calls_without_usage` 分开）—— 账上 0 个 token 不等于没花钱；
3. 没配阈值时一条告警都不报；配了就点名是哪条规则触发的，并且同一处只报一次。
"""

from __future__ import annotations

import logging

import pytest

from app.cost import CAPABILITIES, UsageLedger

CHAT_USAGE = {"prompt_tokens": 19, "completion_tokens": 61, "total_tokens": 80}


@pytest.fixture(autouse=True)
def _clean_ledger():
    from app.cost import LEDGER

    LEDGER.reset()
    LEDGER.configure()
    yield
    LEDGER.reset()
    LEDGER.configure()


def test_totals_accumulate_per_capability_without_leaking() -> None:
    led = UsageLedger()
    led.record("chat", CHAT_USAGE)
    led.record("chat", {"prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3})
    led.record("insight", {"prompt_tokens": 10, "completion_tokens": 0, "total_tokens": 10})

    snap = led.snapshot()
    assert snap["chat"] == {"calls": 2, "calls_without_usage": 0, "prompt_tokens": 20,
                            "completion_tokens": 63, "total_tokens": 83}
    assert snap["insight"]["calls"] == 1 and snap["insight"]["total_tokens"] == 10
    # 同时确认没被记到的能力是一串干净的 0，而不是"少算一点"
    assert snap["marketing"] == {"calls": 0, "calls_without_usage": 0, "prompt_tokens": 0,
                                 "completion_tokens": 0, "total_tokens": 0}


def test_missing_usage_is_counted_separately_not_as_zero_tokens() -> None:
    led = UsageLedger()
    led.record("rerank_l2", None)

    row = led.snapshot()["rerank_l2"]
    assert row["calls"] == 1, "没有 usage 也**发生过一次调用**，这一发必须进 calls"
    assert row["calls_without_usage"] == 1, "缺口要单独可见 —— ⛔ 不许按 0 token 混进平均"
    assert row["total_tokens"] == 0


def test_unknown_capability_goes_to_its_own_bucket_and_warns(caplog) -> None:
    led = UsageLedger()
    with caplog.at_level(logging.WARNING, logger="mall-ai.cost"):
        led.record("markting", CHAT_USAGE)          # 故意拼错

    assert led.snapshot()["unknown"]["calls"] == 1, "⛔ 不许静默吞掉"
    assert led.snapshot()["marketing"]["calls"] == 0, "也不许并进最像的那个能力"
    assert any("未知能力标签" in r.getMessage() for r in caplog.records), "要留一条 WARNING"


def test_alerts_fire_at_threshold_and_only_once(caplog) -> None:
    led = UsageLedger()
    # 阈值定在 2 次调用 / 200 token：三次 × 80 token = 240，两条规则都应当触发
    led.configure(max_calls_per_capability=2, max_total_tokens=200)

    assert led.alerts(max_calls_per_capability=2, max_total_tokens=200) == [], "还没到线"

    with caplog.at_level(logging.WARNING, logger="mall-ai.cost"):
        led.record("chat", CHAT_USAGE)
        led.record("chat", CHAT_USAGE)              # 第二次到达阈值
        led.record("chat", CHAT_USAGE)              # 第三次仍然超过阈值

    alerts = led.alerts(max_calls_per_capability=2, max_total_tokens=200)
    assert any(item.startswith("calls[chat]") for item in alerts), alerts
    assert any(item.startswith("total-tokens") for item in alerts), alerts
    # 告警按规则去重，不按消息去重：三次调用乘两条规则，恰好两条告警，而不是每次调用一条（那样会有 6 条）
    lines = [r.getMessage() for r in caplog.records if "cost 告警" in r.getMessage()]
    assert len(lines) == 2, lines
    assert sum(1 for x in lines if x.startswith("cost 告警（chat 触发）：calls[chat]")) == 1, lines
    assert sum(1 for x in lines if "total-tokens" in x) == 1, lines


def test_no_threshold_configured_never_raises_an_alarm(caplog) -> None:
    led = UsageLedger()
    led.configure()                                  # 两个都 0 = 关闭
    with caplog.at_level(logging.WARNING, logger="mall-ai.cost"):
        for _ in range(5):
            led.record("chat", CHAT_USAGE)

    assert led.alerts() == []
    assert not [r for r in caplog.records if "cost 告警" in r.getMessage()]


def test_summary_text_says_price_is_unset_instead_of_inventing_one() -> None:
    led = UsageLedger()
    led.record("chat", CHAT_USAGE)

    assert "未配单价" in led.summary_text(), "没给单价必须明说，⛔ 不许折出一个估的金额"
    priced = led.summary_text(price_per_1k_prompt=1.0, price_per_1k_completion=2.0)
    assert "0.1410" in priced, priced          # 19/1000*1 + 61/1000*2 = 0.019 + 0.122
    assert "未配单价" not in priced


# 历史上有两条"真流路记账"接线用例（走 /chat/stream 记 chat 档），随对话链剔除；
# 端点级的记账接线现在由 test_nightly_eval 的产品链用例与 test_rate_limit 的 insight 用例覆盖。


def test_every_declared_capability_has_a_row() -> None:
    """新增能力时必须同时在调用点接上记账；这里保证 `CAPABILITIES` 里每一项在快照中都有一个可读的桶。"""
    assert set(UsageLedger().snapshot()) == set(CAPABILITIES) | {"unknown"}
