# -*- coding: utf-8 -*-
"""P4-1 新规则（A7 下单幂等 / A8 发货超期 / E3 死信积压）与只读对账作业的测试——无外部服务档。

覆盖：
- 规则形制：source/params/cursor/rescan 与只读守卫（SELECT 头 + 禁词；表面只在授权白名单内）；
- E3 取数器：只回**已积压**的 DLQ 行（健康队列/未知队列不回）；非 2xx 原样抛（sweep 记 failed）；
- 对照同构：A7 阴性对照与检测口径同 join、只翻窗口方向——这是「误报对照」的结构保证；
- 参数注册：dup_window/sla_days 进 Settings（缺省 120s/3 天），sweep 装配可取到。

真库读数（对照计数/命中明细）走 `jobs/ops_rule_probe.py` 活体对账，不在本文件。
"""

from __future__ import annotations

import httpx
import re

from app import ops_rules
from app.config import Settings
from jobs import ops_detect, ops_rule_probe

FORBIDDEN = ("INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "CREATE")
#: ops_reader 的授权白名单（本批两条 SQL 规则只许落这两张表；全量清单见 test_ops_detect.py）。
P4_TABLE_WHITELIST = ("oms_order", "oms_order_item")


def _assert_readonly(sql: str) -> None:
    assert sql.strip().startswith("SELECT"), f"SQL 不是只读 SELECT：{sql[:60]}…"
    upper = sql.upper()
    for bad in FORBIDDEN:
        # 词界正则（与 test_ops_detect.py 同款）：`delete_status` 列名不算写关键词
        assert not re.search(rf"\b{bad}\b", upper), f"SQL 含写/DDL 关键词 {bad}"


def _tables_of(sql: str) -> set[str]:
    """粗提 FROM/JOIN 后的表名（规则 SQL 都是显式白名单表，够用）。"""
    tables = set()
    for keyword in ("FROM", "JOIN"):
        parts = sql.upper().split(keyword)
        for part in parts[1:]:
            name = part.strip().split()[0].strip("`").lower()
            if name and name not in ("SELECT", "(", "DUAL"):
                tables.add(name)
    return tables


def test_a7_rule_shape_and_readonly():
    rule = ops_rules.RULES_BY_ID["A7"]
    assert rule.incident_type == "ORDER_IDEMPOTENCY_SUSPECT" and rule.source == "sql"
    assert rule.params == ("dup_window", "batch") and rule.cursor_field == "o2.id"
    assert rule.rescan is True and rule.repairable is False  # 检测扩域不带出执行权限
    _assert_readonly(rule.sql)
    tables = _tables_of(rule.sql)
    assert tables <= set(P4_TABLE_WHITELIST), f"A7 摸了未授权表：{tables - set(P4_TABLE_WHITELIST)}"


def test_a8_rule_shape_and_readonly():
    rule = ops_rules.RULES_BY_ID["A8"]
    assert rule.incident_type == "UNSHIPPED_OVER_SLA" and rule.source == "sql"
    assert rule.params == ("sla_days", "batch") and rule.rescan is True
    assert rule.repairable is False and rule.tier == "NEEDS-API"  # 通知面缺通道（矩阵 A-6）
    _assert_readonly(rule.sql)
    assert _tables_of(rule.sql) == {"oms_order"}


def test_e3_rule_shape_and_dlq_names():
    rule = ops_rules.RULES_BY_ID["E3"]
    assert rule.incident_type == "DLQ_BACKLOG" and rule.source == "http" and rule.sql is None
    assert rule.tier == "READ-ONLY" and rule.repairable is False
    # 队列名与 mall-portal QueueEnum 逐字一致（⛔ 写错队列名 = 永远 0 积压的假绿）
    assert ops_detect.DLQ_QUEUES == ("mall.order.cancel.failed", "mall.seckill.cancel.failed")


class _FakeHttp:
    def __init__(self, payload, status=200):
        self.payload = payload
        self.status = status
        self.calls = []

    def get(self, url, auth=None):
        self.calls.append((url, auth))
        if self.status >= 400:
            raise httpx.HTTPStatusError("err", request=None, response=None)
        return self

    def raise_for_status(self):
        if self.status >= 400:
            raise httpx.HTTPStatusError("err", request=None, response=None)

    def json(self):
        return self.payload


def test_e3_fetcher_returns_only_backlogged_dlq():
    payload = [
        {"name": "mall.order.cancel.failed", "messages": 3},
        {"name": "mall.seckill.cancel.failed", "messages": 0},   # 健康：不回
        {"name": "mall.order.cancel", "messages": 99},           # 业务队列：不盯
        {"name": "mall.order.direct", "messages": 5},            # 交换机同名噪音：不盯
    ]
    http = _FakeHttp(payload)
    rows = ops_detect.http_rabbitmq_dlq(
        http, base_url="http://127.0.0.1:15672/", user="u", password="p")
    assert rows == [{"queue": "mall.order.cancel.failed", "messages": 3}]
    assert http.calls and http.calls[0][0] == "http://127.0.0.1:15672/api/queues"
    assert rows[0]["queue"] in ops_detect.DLQ_QUEUES


def test_e3_fetcher_propagates_http_error():
    try:
        ops_detect.http_rabbitmq_dlq(_FakeHttp([], status=401),
                                     base_url="http://x", user="u", password="p")
        raise AssertionError("401 必须原样抛（sweep 记 failed/note），不许静默成 0 积压")
    except httpx.HTTPStatusError:
        pass


def test_a7_control_mirrors_detection_with_flipped_window():
    """误报对照的结构保证：A7 对照与检测同 join/同 EXISTS，只有窗口方向翻转。"""
    rule_sql = ops_rules.RULES_BY_ID["A7"].sql.upper()
    control = ops_rule_probe.CONTROLS["A7"].upper()
    for must in ("O2.MEMBER_ID = O1.MEMBER_ID", "O2.PAY_AMOUNT = O1.PAY_AMOUNT",
                 "Y.PRODUCT_ID = X.PRODUCT_ID", "OMS_ORDER_ITEM"):
        assert must in control, f"对照缺同构条件 {must}"
    assert "BETWEEN 0 AND %(DUP_WINDOW)S" in rule_sql
    assert "> %(DUP_WINDOW)S" in control and "BETWEEN 0 AND" not in control
    for rule_id, control_sql in ops_rule_probe.CONTROLS.items():
        if control_sql:
            _assert_readonly(control_sql)


def test_new_params_registered_in_settings():
    assert "ops_detect_dup_window_seconds" in Settings.__annotations__
    assert "ops_detect_unshipped_sla_days" in Settings.__annotations__
    assert Settings.__annotations__["ops_detect_dup_window_seconds"] == "int"


def test_probe_e3_skips_without_credentials(monkeypatch):
    monkeypatch.delenv(ops_detect.RABBITMQ_USER_ENV, raising=False)
    monkeypatch.delenv(ops_detect.RABBITMQ_PASSWORD_ENV, raising=False)
    out = ops_rule_probe.probe_e3(_FakeHttp([]))
    assert out["status"] == "skip" and "MALL_OPS_RABBITMQ_USER" in out["note"]
