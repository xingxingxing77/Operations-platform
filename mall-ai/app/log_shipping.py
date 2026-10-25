"""L1e 集中日志的 mall-ai 出口：logging.Handler → Vector TCP（与 Java 同一条 4560 通路）。

Java 服务经 logstash-logback-encoder 把记录编成 JSON 行发 Vector（`document/vector/vector.toml`
的 socket source）；本模块给 Python 侧同一条冻结字段白名单的出口，让 worker/服务的日志
进入同一批 `ops-logs-*` 索引 —— Java 用 MDC（`OpsLogMdc`），Python 用 ContextVar
（`log_fields`），语义相同：业务身份键（order_id / run_id / message_id / …）在知道对象
身份的那一刻绑定，离开作用域恢复，值随当条日志入索引。

失败语义（与整条管道的约定一致）：Vector 不可达时**丢弃并计数**，⛔ 阻塞业务或抛错；
logging 挂了不该让诊断 run 失败 —— 采集层断了由 Vector 侧的缓冲/告警口径负责。
默认关闭（`mall.ai.log-ship.enabled` 缺省 false）：不配 Nacos 就不挂 handler，零行为变化。
"""

from __future__ import annotations

import datetime
import json
import logging
import os
import socket
import threading
from contextlib import contextmanager
from contextvars import ContextVar

from app.tracecontext import current_traceparent

#: 冻结的业务身份键（与 logback pattern / Vector only_fields 的同名键子集；
#: 测试用 `tests/test_ops_log_shipping.py` 对 vector.toml 的 only_fields 逐键对齐）
CONTEXT_KEYS = frozenset({
    "event_name", "order_id", "object_ref", "correlation_id", "run_id",
    "message_id", "delivery_attempt_id", "error_code",
})

_FIELDS: ContextVar[dict[str, str] | None] = ContextVar("ops_log_fields", default=None)


@contextmanager
def log_fields(**fields):
    """把非空业务身份键绑进当前上下文（同 Java 侧 OpsLogMdc.bind 的 try-with-resources）。

    只收 ``CONTEXT_KEYS`` 里的键：白名单外的键在这里拦下，而不是进了 ES 才被
    ``dynamic=strict`` 拒单（拒单丢的是整条日志）。嵌套绑定时内层覆盖外层、退出后恢复。
    """
    merged = {k: str(v) for k, v in fields.items()
              if k in CONTEXT_KEYS and v is not None and v != ""}
    token = _FIELDS.set({**(_FIELDS.get() or {}), **merged})
    try:
        yield
    finally:
        _FIELDS.reset(token)


def context_fields() -> dict[str, str]:
    """当前上下文的业务身份键快照（handler 调用；测试也用它断言绑定语义）。"""
    return dict(_FIELDS.get() or {})


def _trace_ids() -> tuple[str | None, str | None]:
    """从当前 W3C traceparent（00-<32hex>-<16hex>-..）取 trace_id / span_id。

    没有活跃 trace 时两值都是 None ⇒ 字段缺省不进 JSON（Java 侧 MDC 同理是空串）。
    """
    parent = current_traceparent()
    if not parent:
        return None, None
    parts = parent.split("-")
    if len(parts) != 4 or len(parts[1]) != 32 or len(parts[2]) != 16:
        return None, None
    return parts[1], parts[2]


class VectorJsonHandler(logging.Handler):
    """把 LogRecord 编成冻结白名单的 JSON 行发 Vector（TCP，一行一条）。"""

    def __init__(self, host: str, port: int = 4560, *, service: str = "mall-ai",
                 environment: str = "dev", timeout: float = 1.0,
                 sock_factory=None, clock=None):
        super().__init__(level=logging.INFO)
        self._host = host
        self._port = port
        self._service = service
        self._environment = environment
        self._timeout = timeout
        self._sock_factory = sock_factory or _default_socket_factory
        self._clock = clock or (lambda: datetime.datetime.now().astimezone())
        self._sock: socket.socket | None = None
        self._lock = threading.Lock()
        #: 发送失败被丢弃的条数（健康检查/排障用；非指标口径，不做精确计数承诺）
        self.dropped = 0

    # -- 编码（独立成方法：测试对 JSON 形状逐键断言，不真开 socket） --
    def encode(self, record: logging.LogRecord) -> str:
        payload: dict[str, object] = {
            "@timestamp": self._clock().isoformat(timespec="milliseconds"),
            "project": "mall-dev",
            "environment": self._environment,
            "level": record.levelname,
            "service": self._service,
            "pid": os.getpid(),
            "thread": threading.current_thread().name,
            "class": record.name,
            "message": record.getMessage(),
        }
        if record.exc_info:
            payload["stack_trace"] = self.format_exception(record)
        trace_id, span_id = _trace_ids()
        if trace_id:
            payload["trace_id"] = trace_id
            payload["span_id"] = span_id
        payload.update(context_fields())
        return json.dumps(payload, ensure_ascii=False)

    def format_exception(self, record: logging.LogRecord) -> str:
        import traceback
        return "".join(traceback.format_exception(*record.exc_info)) if record.exc_info else ""

    # -- 发送：尽力而为，任何异常都吞掉并计数（⛔ 让日志把业务打挂） --
    def emit(self, record: logging.LogRecord) -> None:
        try:
            line = (self.encode(record) + "\n").encode("utf-8")
            with self._lock:
                if self._sock is None:
                    self._sock = self._sock_factory(self._host, self._port, self._timeout)
                self._sock.sendall(line)
        except Exception:  # noqa: BLE001 —— 断流计数后丢弃；下次 emit 重连
            self.dropped += 1
            with self._lock:
                self._close_locked()

    def _close_locked(self) -> None:
        if self._sock is not None:
            try:
                self._sock.close()
            except Exception:  # noqa: BLE001
                pass
            self._sock = None

    def close(self) -> None:
        with self._lock:
            self._close_locked()
        super().close()


def _default_socket_factory(host: str, port: int, timeout: float) -> socket.socket:
    sock = socket.create_connection((host, port), timeout=timeout)
    return sock


def attach_from_settings(settings, root: logging.Logger | None = None) -> VectorJsonHandler | None:
    """按设置挂 handler（未启用回 None）。进程内挂一次：main.py 的 lifespan 与 jobs 入口各自调用。"""
    if not getattr(settings, "log_ship_enabled", False):
        return None
    host = getattr(settings, "log_ship_host", None)
    if not host:
        raise ValueError("mall.ai.log-ship.enabled=true 但 mall.ai.log-ship.host 未配置（fail-loud，不静默丢弃）")
    handler = VectorJsonHandler(
        host, int(getattr(settings, "log_ship_port", 4560) or 4560),
        service="mall-ai",
        environment=getattr(settings, "log_ship_environment", "dev") or "dev",
    )
    (root or logging.getLogger()).addHandler(handler)
    return handler
