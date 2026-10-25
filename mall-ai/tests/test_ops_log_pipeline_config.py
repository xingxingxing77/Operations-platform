# -*- coding: utf-8 -*-
"""L1e 日志采集配置判据（零服务、纯文件）。

钉住三件容易漂移的事：
1. Vector 只接 4560、JSON 解码、走 remap 生成 `body_redacted` 并删除原始 `message`；
2. ES 索引模板的字段名与 logback 冻结字段一致，且 `dynamic=strict`、保留策略指向 14 天 ILM；
3. logback 的 JSON 出口确实带 trace/span/order 等字段（⛔ 只在文档里写、代码没输出）。

配置本身**未部署**；本测试只证明三份文件彼此一致，不证明 Vector/ES 已跑通。
"""

from __future__ import annotations

import json
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

VECTOR = ROOT / "document" / "vector" / "vector.toml"
TEMPLATE = ROOT / "document" / "elasticsearch" / "ops-logs-index-template.json"
ILM = ROOT / "document" / "elasticsearch" / "ops-logs-ilm-policy.json"
LOGBACK = ROOT / "mall-common" / "src" / "main" / "resources" / "logback-spring.xml"

REQUIRED_LOG_FIELDS = {
    "trace_id", "span_id", "event_name", "order_id", "object_ref", "correlation_id",
    "run_id", "message_id", "delivery_attempt_id", "error_code",
}


def _vector() -> dict:
    with VECTOR.open("rb") as fh:
        return tomllib.load(fh)


def test_vector_reads_json_on_4560_and_redacts_before_index():
    cfg = _vector()
    source = cfg["sources"]["ops_logs"]
    assert source["type"] == "socket"
    assert source["mode"] == "tcp"
    assert source["address"].endswith(":4560")
    assert source["decoding"]["codec"] == "json"

    transform = cfg["transforms"]["ops_logs_redact"]
    assert transform["type"] == "remap"
    assert transform["inputs"] == ["ops_logs"]
    body = transform["source"]
    assert "body_redacted" in body
    assert "del(.message)" in body
    # 至少覆盖 token/密码/手机号/邮箱四类；具体正则可在部署前再收紧，但不能没有
    assert "token" in body.lower()
    assert "1[3-9]" in body
    assert "@" in body

    sink = cfg["sinks"]["es_ops_logs"]
    assert sink["type"] == "elasticsearch"
    assert sink["inputs"] == ["ops_logs_redact"]
    # d9e78426 部署修正后 sink 走 Vector 现行 bulk API：索引名在 bulk.index（旧 key 是顶层 index）
    assert sink["mode"] == "bulk"
    assert sink["bulk"]["index"] == "ops-logs-%Y.%m.%d"
    assert sink["auth"]["strategy"] == "basic"
    assert "${ES_ENDPOINT}" == sink["endpoint"]
    assert sink["buffer"]["when_full"] == "drop_newest"


def test_es_template_freezes_fields_and_retention():
    template = json.loads(TEMPLATE.read_text(encoding="utf-8"))
    assert template["index_patterns"] == ["ops-logs-*"]
    mappings = template["template"]["mappings"]
    assert mappings["dynamic"] == "strict"
    properties = mappings["properties"]
    for field in ("@timestamp", "service", "level", "body_redacted", "stack_trace", *REQUIRED_LOG_FIELDS):
        assert field in properties, f"索引模板缺字段 {field}"
    # Vector 已删除原始 message；模板不建这一列，防止“以为能搜原文”
    assert "message" not in properties
    assert template["template"]["settings"]["index.lifecycle.name"] == "ops-logs-14d"

    ilm = json.loads(ILM.read_text(encoding="utf-8"))["policy"]
    assert ilm["phases"]["delete"]["min_age"] == "14d"


def test_logback_json_emits_the_frozen_fields():
    src = LOGBACK.read_text(encoding="utf-8")
    for field in REQUIRED_LOG_FIELDS | {"environment", "message", "stack_trace"}:
        assert f'"{field}"' in src, f"logback JSON 出口缺字段 {field}"
    # 唯一出口 pattern（4560，root 全级别；4561/4562/4563 分流口 2026-10-26 已摘）带 trace/span
    assert src.count('"trace_id"') == 1
    assert src.count('"span_id"') == 1
    # 分流口真的摘干净：多一个 456x 口就是无人接收的 TCP 重试
    for port in ("4561", "4562", "4563"):
        assert f":{port}<" not in src, f"分流口 {port} 未摘干净"
