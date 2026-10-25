# -*- coding: utf-8 -*-
"""L1e mall-ai 侧集中日志出口判据（零服务）。

钉四件事：
1. **JSON 形状**：VectorJsonHandler 编出的每行都是合法 JSON，且**只含** Vector `only_fields`
   白名单里的键（dynamic=strict 的索引会拒掉任何多带的列，拒单丢整条日志）；
2. **身份键语义**：`log_fields` 绑定的业务键进 payload、退出恢复、白名单外的键被拦；
   trace_id/span_id 从当前 traceparent 解析，没有活跃 trace 就两个字段都不出；
3. **失败容忍**：socket 抛错 ⛔ 冒泡到业务（logging 不能把诊断 run 打挂），丢弃计数；
4. **配置门**：`mall.ai.log-ship.*` 四键缺省关（不挂 handler），开了不配 host ⇒ fail-loud。
"""

from __future__ import annotations

import json
import logging
import tomllib
from pathlib import Path

import pytest

from app import log_shipping
from app.config import parse_config

ROOT = Path(__file__).resolve().parents[2]

#: parse_config 的必填凭据走 env（夹具给假值；真值只在运行时环境，⛔ 写进文件）
_ENV = {"MALL_AI_LLM_API_KEY": "test-only", "MALL_AI_INTERNAL_TOKEN": "test-only"}
VECTOR = ROOT / "document" / "vector" / "vector.toml"


def _only_fields() -> set[str]:
    with VECTOR.open("rb") as fh:
        cfg = tomllib.load(fh)
    return set(cfg["sinks"]["es_ops_logs"]["encoding"]["only_fields"])


def _mk_record(msg: str = "run_id=60 结束", args=()) -> logging.LogRecord:
    return logging.LogRecord(
        name="mall-ai.ops_test", level=logging.INFO, pathname=__file__, lineno=1,
        msg=msg, args=args, exc_info=None, func="test")


def _capture_handler(**handler_kwargs) -> tuple[log_shipping.VectorJsonHandler, list[str]]:
    """sock_factory 替身把发出的行收进列表（不真开 socket）。"""
    lines: list[str] = []

    class FakeSock:
        def sendall(self, data: bytes) -> None:
            lines.append(data.decode("utf-8"))

        def close(self) -> None:  # noqa: D102
            pass

    handler = log_shipping.VectorJsonHandler(
        "vector.local", 4560, sock_factory=lambda h, p, t: FakeSock(), **handler_kwargs)
    return handler, lines


def test_encoded_line_is_json_with_only_whitelisted_fields():
    handler, lines = _capture_handler()
    with log_shipping.log_fields(run_id="60", event_name="ops.diagnosis.run", order_id=285):
        handler.emit(_mk_record())
    assert len(lines) == 1
    payload = json.loads(lines[0].rstrip("\n"))
    # 白名单单点：ES 出口白名单 ∪ {message}——message 是 Vector remap 的原料
    # （remap 读 .message 生成 body_redacted 后删除；Java 侧 logback 同样发 message）
    assert set(payload.keys()) <= _only_fields() | {"message"}
    assert payload["service"] == "mall-ai"
    assert payload["project"] == "mall-dev"
    assert payload["level"] == "INFO"
    assert payload["class"] == "mall-ai.ops_test"
    assert payload["message"] == "run_id=60 结束"
    assert payload["run_id"] == "60"
    assert payload["event_name"] == "ops.diagnosis.run"
    assert payload["order_id"] == "285"   # 键值一律字符串（ES keyword，与 Java 侧同形）
    # 无活跃 trace（默认 traceparent 为 None）⇒ trace 两键都不出
    assert "trace_id" not in payload
    assert "span_id" not in payload


def test_context_fields_bind_restore_and_filter_unknown_keys():
    assert log_shipping.context_fields() == {}
    with log_shipping.log_fields(run_id="60"):
        assert log_shipping.context_fields() == {"run_id": "60"}
        with log_shipping.log_fields(run_id="61", order_id=285, not_in_whitelist="x", empty=""):
            # 白名单外的键在这里拦下（进 ES 才拦 = 整条日志被拒）；空值跳过
            assert log_shipping.context_fields() == {"run_id": "61", "order_id": "285"}
        assert log_shipping.context_fields() == {"run_id": "60"}
    assert log_shipping.context_fields() == {}


def test_trace_ids_come_from_current_traceparent(monkeypatch):
    # 主路径：monkeypatch current_traceparent（emit 与 _trace_ids 都从它取）
    monkeypatch.setattr(log_shipping, "current_traceparent",
                        lambda: "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
    assert log_shipping._trace_ids() == ("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
    monkeypatch.setattr(log_shipping, "current_traceparent", lambda: None)
    assert log_shipping._trace_ids() == (None, None)
    # 畸形 traceparent 两字段都不出（⛔ 拿半截值冒充）
    monkeypatch.setattr(log_shipping, "current_traceparent", lambda: "garbage")
    assert log_shipping._trace_ids() == (None, None)

    # 端到端：有活跃 trace 时 payload 带 trace/span
    handler, lines = _capture_handler()
    monkeypatch.setattr(log_shipping, "current_traceparent",
                        lambda: "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
    handler.emit(_mk_record())
    payload = json.loads(lines[0].rstrip("\n"))
    assert payload["trace_id"] == "4bf92f3577b34da6a3ce929d0e0e4736"
    assert payload["span_id"] == "00f067aa0ba902b7"


def test_socket_failure_is_counted_not_raised():
    def boom(host, port, timeout):
        raise ConnectionRefusedError("vector down")

    handler = log_shipping.VectorJsonHandler("vector.local", 4560, sock_factory=boom)
    handler.emit(_mk_record())          # ⛔ 不抛：日志发送失败不许打挂业务
    handler.emit(_mk_record())
    assert handler.dropped == 2


def test_settings_default_off_and_fail_loud_without_host():
    # 缺省：不带 mall.ai.log-ship.* ⇒ 关，且 attach 回 None（零行为变化）。
    # YAML 夹具带上 parse_config 的必填三键（缺键会 ConfigError，与 log-ship 无关）
    base = "mall:\n  ai:\n    llm:\n      base-url: http://x\n      model: m\n    portal:\n      base-url: http://y\n"
    settings = parse_config(base, env=_ENV)
    assert settings.log_ship_enabled is False
    assert log_shipping.attach_from_settings(settings) is None

    # 开而不配 host ⇒ fail-loud（不是静默丢日志）
    enabled = parse_config(base + "    log-ship:\n      enabled: true\n", env=_ENV)
    assert enabled.log_ship_enabled is True
    with pytest.raises(ValueError):
        log_shipping.attach_from_settings(enabled)

    # 四键全配 ⇒ 挂上指定 logger（收尾摘掉）
    full = parse_config(base + "    log-ship:\n      enabled: true\n      host: 192.168.100.1\n"
                              "      port: 4560\n      environment: dev\n", env=_ENV)
    root = logging.getLogger("mall-ai.ship-test")
    handler = log_shipping.attach_from_settings(full, root=root)
    try:
        assert handler is not None and handler in root.handlers
        assert full.log_ship_port == 4560
        assert full.log_ship_environment == "dev"
    finally:
        root.removeHandler(handler)
        handler.close()
