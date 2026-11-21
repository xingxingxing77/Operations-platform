# -*- coding: utf-8 -*-
"""告警分发器的测试（`jobs/ops_alert_dispatcher.py` + `app/ops_alert_outbox.py`）——无外部服务档。

覆盖：
- 退避纯函数：5s 起步翻倍、帽 3600s 封顶（`alert_backoff_seconds`）；
- 送达通道：webhook 未配 = log 兜底恒成功；HTTP 2xx = webhook；非 2xx/异常 = 分发失败带错误串；
- 一轮分发（假 store 记账）：成功置 SENT、失败走 mark_failed、死信计数正确；
- 请求体：payload 列（JSON 字符串）解析，坏 JSON 按原文透传 ⛔ 丢内容。

真库路径（enqueue 幂等 / fetch_due 时刻过滤 / mark_failed 的 SQL 退避与死信判定）归活体冒烟
（MALL_OPS_* 凭据批），不在本文件——此处 store 全用假件，只验调度与记账编排。
"""

from __future__ import annotations

import json

from app.ops_alert_outbox import (DEFAULT_MAX_BACKOFF_SECONDS, alert_backoff_seconds)
from jobs import ops_alert_dispatcher as dispatcher


def test_alert_backoff_grows_and_caps():
    """5s 起步翻倍：第 1~6 次失败 = 5/10/20/40/80/160，第 11 次起封顶 3600s。"""
    assert [alert_backoff_seconds(k) for k in (1, 2, 3, 4, 5, 6)] == [5.0, 10.0, 20.0, 40.0, 80.0, 160.0]
    assert alert_backoff_seconds(11) == DEFAULT_MAX_BACKOFF_SECONDS
    assert alert_backoff_seconds(99) == DEFAULT_MAX_BACKOFF_SECONDS


def test_effective_interval_clamps_to_floor():
    assert dispatcher.effective_interval(0) == 5.0
    assert dispatcher.effective_interval(4) == 5.0
    assert dispatcher.effective_interval(15) == 15.0


_ROW = {"id": 7, "dedup_key": "alert:demo", "alert_type": "incident_created",
        "incident_id": 42, "payload": json.dumps({"title": "x"}, ensure_ascii=False), "attempts": 0}


def test_deliver_row_log_fallback_when_no_webhook():
    """webhook 未配置 ⇒ log 兜底恒成功（channel='log'），告警进运行日志。"""
    ok, channel, error = dispatcher.deliver_row(_ROW, webhook_url=None)
    assert ok is True and channel == "log" and error is None


def test_deliver_row_webhook_success():
    ok, channel, error = dispatcher.deliver_row(_ROW, webhook_url="http://hook", http_post=lambda u, b: 200)
    assert ok is True and channel == "webhook" and error is None


def test_deliver_row_webhook_non_2xx_is_failure():
    ok, channel, error = dispatcher.deliver_row(_ROW, webhook_url="http://hook", http_post=lambda u, b: 500)
    assert ok is False and channel is None and error == "webhook HTTP 500"


def test_deliver_row_webhook_exception_is_failure():
    def _boom(url, body):
        raise ConnectionError("down")
    ok, channel, error = dispatcher.deliver_row(_ROW, webhook_url="http://hook", http_post=_boom)
    assert ok is False and channel is None and "ConnectionError" in error


class _FakeStore:
    """记账假件：mark_failed 的返回状态按行预置（模拟 SQL 里 attempts 耗尽后的死信判定）。"""

    def __init__(self, rows, dead_row_ids=()):
        self.rows = rows
        self.dead_row_ids = set(dead_row_ids)
        self.sent = []
        self.failed = []

    def fetch_due(self, *, limit=20):
        return self.rows[:limit]

    def mark_sent(self, row_id, *, channel):
        self.sent.append((row_id, channel))

    def mark_failed(self, row_id, *, error, **_ignored):
        self.failed.append((row_id, error))
        return "DEAD" if row_id in self.dead_row_ids else "PENDING"


def test_dispatch_round_mixed_bookkeeping():
    """一轮三分：webhook 成功置 SENT、HTTP 500 走 mark_failed、重试耗尽行计进 dead。"""
    rows = [
        dict(_ROW, id=1, dedup_key="alert:a"),
        dict(_ROW, id=2, dedup_key="alert:b"),
        dict(_ROW, id=3, dedup_key="alert:c"),
    ]
    store = _FakeStore(rows, dead_row_ids={3})  # 行 3 预置为重试耗尽（第 8 次失败）
    codes = {"alert:a": 200, "alert:b": 503, "alert:c": 503}
    sent, failed, dead = dispatcher.dispatch_round(
        store, webhook_url="http://hook",
        http_post=lambda u, b: codes[b["dedup_key"]])
    assert (sent, failed, dead) == (1, 1, 1)
    assert store.sent == [(1, "webhook")]
    assert store.failed == [(2, "webhook HTTP 503"), (3, "webhook HTTP 503")]


def test_dispatch_round_dead_counted_when_store_reports_dead():
    store = _FakeStore([dict(_ROW, id=9, dedup_key="alert:dead")], dead_row_ids={9})
    sent, failed, dead = dispatcher.dispatch_round(
        store, webhook_url="http://hook", http_post=lambda u, b: 503)
    assert (sent, failed, dead) == (0, 0, 1)


def test_webhook_body_parses_payload_and_tolerates_bad_json():
    row = dict(_ROW, payload="{bad json")
    body = dispatcher._webhook_body(row)
    assert body["dedup_key"] == "alert:demo" and body["incident_id"] == 42
    assert body["payload"] == {"payload_raw": "{bad json"}  # ⛔ 丢内容：坏 JSON 原文透传
    row2 = dict(_ROW, payload=json.dumps({"title": "x"}))
    assert dispatcher._webhook_body(row2)["payload"] == {"title": "x"}
