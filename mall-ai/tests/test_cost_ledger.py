"""M7 · 成本分账与告警的判据（卡在 `plan/08` 卡·批80，判据 1~6 全部**离线**可跑）。

三条口径各有一条读数：
1. 按能力累加、**互不污染**；
2. 🔴 **没有 usage 要单独记**（`calls` 与 `calls_without_usage` 分开）—— 账上 0 ≠ 没花钱；
3. 不配阈值 ⇒ 一条都不报；配了就点名，且**同一处只报一次**。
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
    # 阳性对照：没被记到的能力头上是干净的 0（而不是"少算一点"）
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
    # 线定在 2 次调用 / 200 token：3 发 × 80 token = 240 ⇒ 两条规则都该到线
    led.configure(max_calls_per_capability=2, max_total_tokens=200)

    assert led.alerts(max_calls_per_capability=2, max_total_tokens=200) == [], "还没到线"

    with caplog.at_level(logging.WARNING, logger="mall-ai.cost"):
        led.record("chat", CHAT_USAGE)
        led.record("chat", CHAT_USAGE)              # 第 2 发到线
        led.record("chat", CHAT_USAGE)              # 第 3 发仍在线上

    alerts = led.alerts(max_calls_per_capability=2, max_total_tokens=200)
    assert any(item.startswith("calls[chat]") for item in alerts), alerts
    assert any(item.startswith("total-tokens") for item in alerts), alerts
    # 🔴 去重（按**规则**去、不按消息去）：三发 × 两条规则 ⇒ 恰好两条告警，⛔ 不是"每发一条"（3 发会变 6 条）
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


async def test_the_real_chat_stream_records_one_call_with_its_tokens(build_app) -> None:
    from app.cost import LEDGER
    from tests.conftest import open_stream

    app = build_app(usage=CHAT_USAGE)
    status, _, _ = await open_stream(app, content="你好呀")
    assert status == 200

    row = LEDGER.snapshot()["chat"]
    assert row["calls"] == 1, "接线口径：这一发必须记到 chat 头上"
    assert row["total_tokens"] == 80 and row["calls_without_usage"] == 0


async def test_the_real_chat_stream_without_usage_counts_the_gap(build_app) -> None:
    """阳性对照的反面：夹具**不设** usage（= 停在首 token 之前那种）⇒ 缺口要看得见。"""
    from app.cost import LEDGER
    from tests.conftest import open_stream

    app = build_app()                       # 默认不设 last_usage
    await open_stream(app, content="你好呀")

    row = LEDGER.snapshot()["chat"]
    assert row["calls"] == 1 and row["calls_without_usage"] == 1
    assert row["total_tokens"] == 0


def test_every_declared_capability_has_a_row() -> None:
    """⛔ 加能力要同时在调用点接上记账 —— 这里保证"清单里的每一档都至少有个桶可读"。"""
    assert set(UsageLedger().snapshot()) == set(CAPABILITIES) | {"unknown"}
