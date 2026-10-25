# -*- coding: utf-8 -*-
"""L1c 轻量 trace 导出：W3C 上下文 + 有界队列 + Zipkin v2 JSON。

边界（刻意保守）：
- 只有上游带合法 `traceparent` 的 `/ops/**` 请求才起 span；⛔ 给每个请求编一个随机 trace。
- 导出失败只记日志、不重试、不阻塞请求；队列满丢弃并计数（⛔ 无限吃内存）。
- admin 仍是查询入口；浏览器不直连 Zipkin，mall-ai 只负责出站上报。
"""

from __future__ import annotations

import logging
import queue
import threading
import time
from typing import Callable

import httpx

from app.tracecontext import (
    TraceContext,
    child_context,
    current_traceparent,
    new_trace,
    parse_traceparent,
    reset,
    set_current,
)

LOGGER = logging.getLogger("mall-ai.tracing")

_BATCH_MAX = 100
_FLUSH_SECONDS = 1.0
_TAG_MAX_CHARS = 256


def zipkin_span(ctx: TraceContext, name: str, start_ns: int, end_ns: int,
                service_name: str, tags: dict | None = None) -> dict:
    """Zipkin v2 span 结构（纯函数，供单测直接断言）。"""
    start_us = max(0, int(start_ns // 1000))
    duration_us = max(0, int((end_ns - start_ns) // 1000))
    span = {
        "traceId": ctx.trace_id,
        "id": ctx.span_id,
        "name": name,
        "timestamp": start_us,
        "duration": duration_us,
        "localEndpoint": {"serviceName": service_name},
        "tags": _clean_tags(tags or {}),
    }
    if ctx.parent_span_id:
        span["parentId"] = ctx.parent_span_id
    return span


def _clean_tags(tags: dict) -> dict[str, str]:
    out: dict[str, str] = {}
    for key, value in tags.items():
        if value is None:
            continue
        text = str(value)
        out[str(key)] = text if len(text) <= _TAG_MAX_CHARS else text[:_TAG_MAX_CHARS] + "…"
    return out


def _default_post(endpoint: str, spans: list[dict]) -> None:
    url = endpoint if endpoint.endswith("/api/v2/spans") else endpoint + "/api/v2/spans"
    # trust_env=False：本机 Zipkin 不交给 Windows 系统代理（同 app/main.py 的 httpx 说明）。
    response = httpx.post(url, json=spans, timeout=2.0, trust_env=False)
    if response.status_code >= 300:
        raise RuntimeError(f"zipkin-http-{response.status_code}")


class SpanExporter:
    """有界队列 + 后台线程批量 POST；endpoint 为空 = 只传播不导出。"""

    def __init__(self, endpoint: str | None, service_name: str = "mall-ai",
                 max_queue: int = 1000,
                 post: Callable[[str, list[dict]], None] | None = None):
        text = (endpoint or "").strip().rstrip("/")
        self.endpoint = text
        self.enabled = bool(text)
        self.service_name = service_name or "mall-ai"
        self.max_queue = max(1, int(max_queue))
        self._post = post or _default_post
        self._queue: queue.Queue[dict] = queue.Queue(maxsize=self.max_queue)
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.dropped = 0
        self._last_error_log = 0.0
        if self.enabled:
            self._thread = threading.Thread(target=self._run, name="mall-ai-trace-export",
                                            daemon=True)
            self._thread.start()

    def export(self, ctx: TraceContext, name: str, start_ns: int, end_ns: int,
               tags: dict | None = None) -> None:
        if not self.enabled:
            return
        span = zipkin_span(ctx, name, start_ns, end_ns, self.service_name, tags)
        try:
            self._queue.put_nowait(span)
        except queue.Full:
            self.dropped += 1
            if self.dropped % 100 == 1:
                LOGGER.warning("trace 导出队列已满，已丢弃 %d 条（⛔ 不无限缓冲）", self.dropped)

    def _run(self) -> None:
        batch: list[dict] = []
        last_flush = time.monotonic()
        while not self._stop.is_set():
            try:
                item = self._queue.get(timeout=0.2)
                batch.append(item)
            except queue.Empty:
                pass
            now = time.monotonic()
            if batch and (len(batch) >= _BATCH_MAX or now - last_flush >= _FLUSH_SECONDS):
                self._flush(batch)
                batch = []
                last_flush = now
        if batch:
            self._flush(batch)

    def _flush(self, batch: list[dict]) -> None:
        try:
            self._post(self.endpoint, batch)
        except Exception as exc:
            now = time.monotonic()
            if now - self._last_error_log >= 60:
                self._last_error_log = now
                LOGGER.warning("trace 导出失败（不影响业务；每分钟最多一条）：%s", exc)

    def close(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3.0)
            self._thread = None
        # 线程可能在进入循环前就收到 stop ⇒ 这里同步排空队列，⛔ 丢掉已产生的 span。
        remaining: list[dict] = []
        while True:
            try:
                remaining.append(self._queue.get_nowait())
            except queue.Empty:
                break
        if remaining:
            self._flush(remaining)


_EXPORTER: SpanExporter | None = None
_EXPORTER_LOCK = threading.Lock()


def get_exporter(settings) -> SpanExporter:
    global _EXPORTER
    if _EXPORTER is None:
        with _EXPORTER_LOCK:
            if _EXPORTER is None:
                _EXPORTER = SpanExporter(
                    getattr(settings, "ops_trace_zipkin_endpoint", None),
                    getattr(settings, "ops_trace_service_name", "mall-ai"),
                    getattr(settings, "ops_trace_max_queue", 1000))
    return _EXPORTER


def outbound_traceparent() -> str | None:
    """出站 HTTP 用：当前有 span 才生成 header（⛔ 编一个随机 trace）。"""
    return current_traceparent()


def begin_root() -> tuple[TraceContext, int, object]:
    """后台作业开新根 trace 并设为当前：返回 (ctx, start_ns, token)。

    调用方负责在 finally 里 `end_root(...)` 复位上下文；根 span 无 parentId，
    下游 HTTP 通过 `outbound_traceparent()` 接同一条 trace。
    """
    ctx = new_trace()
    start_ns = time.time_ns()
    return ctx, start_ns, set_current(ctx)


def end_root(exporter: SpanExporter, ctx: TraceContext, start_ns: int, token,
             *, name: str, tags: dict | None = None) -> None:
    """导出根 span 并复位上下文（导出失败不抛：后台作业不被遥测拖垮）。"""
    try:
        exporter.export(ctx, name, start_ns, time.time_ns(), tags or {})
    except Exception:   # noqa: BLE001 —— 导出器本身异常同样只记日志
        LOGGER.warning("根 span 导出失败（不影响作业结果）", exc_info=True)
    finally:
        reset(token)


def reset_exporter_for_tests() -> None:
    """单测用：关掉并清空进程级 exporter（⛔ 生产路径调用）。"""
    global _EXPORTER
    with _EXPORTER_LOCK:
        if _EXPORTER is not None:
            _EXPORTER.close()
        _EXPORTER = None


def install(app) -> None:
    """挂 HTTP 中间件：只对 `/ops/**` 且带合法 traceparent 的请求起 span。"""

    @app.middleware("http")
    async def _trace_ops(request, call_next):
        settings = getattr(request.app.state, "settings", None)
        if settings is None or not request.url.path.startswith("/ops/"):
            return await call_next(request)
        parent = parse_traceparent(request.headers.get("traceparent"))
        if parent is None:
            return await call_next(request)

        server = child_context(parent)
        token = set_current(server)
        # Zipkin 的 timestamp 是 epoch 微秒：⛔ 用 perf_counter（开机计时）当时间戳。
        start_ns = time.time_ns()
        status = 500
        try:
            response = await call_next(request)
            status = response.status_code
            response.headers["X-Trace-Id"] = server.trace_id
            return response
        finally:
            try:
                get_exporter(settings).export(
                    server, f"{request.method} {request.url.path}", start_ns,
                    time.time_ns(),
                    {"http.method": request.method, "http.path": request.url.path,
                     "http.status_code": status})
            finally:
                reset(token)
