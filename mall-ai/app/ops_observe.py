# -*- coding: utf-8 -*-
"""L1f 中间件只读观察。

四条边界（`plan1/补课线/L1-交易链路监控.md` §8，逐条落在代码里）：
1. **只读**：Redis 走已有的秒杀对账只读口（⛔ 不 SCAN/KEYS、⛔ 不写 key）；RabbitMQ 只 GET 管理 API
   （⛔ 不 basic.get，消费业务消息等于偷走它）；ES 只查显式白名单索引的 health/count/stats（⛔ 任意 DSL）。
2. **未知不是零**：未配置/超时/无权限一律 `completeness != complete` 且带 `error_code`；
   `metrics` 留 `None`。⛔ 把"读不到"写成 0 条积压。
3. **来源与时刻随行**：每条观察都带 `observed_at` 与可选 `freshness_seconds`。
4. **失败不静默**：观察自己的异常由 `collect()` 折成 `unavailable`，⛔ 让整轮采集无声消失。

采集器不建长连接：HTTP 客户端由调用方注入（CLI 建一个、测试用 MockTransport），
与 `app/tools/ops_tools.py` 的"不建 ad-hoc 客户端"同一条纪律。
"""

from __future__ import annotations

import asyncio
import dataclasses
import datetime as dt
from typing import Any, Iterable, Mapping, Sequence
from urllib.parse import quote

import httpx

COLLECTOR_VERSION = "ops-observe/v1"

COMPLETE = "complete"
PARTIAL = "partial"
UNAVAILABLE = "unavailable"
NOT_CONFIGURED = "not_configured"
NOT_APPLICABLE = "not_applicable"

#: RabbitMQ 只读白名单队列（与 RabbitMqConfig 的拓扑逐字对应；⛔ 不扫全 vhost）。
#: 本项目的业务 vhost 是 `/mall`（application.yml 的 spring.rabbitmq.virtual-host），⛔ 用 `/` 会把四条队列全读成不存在。
DEFAULT_RABBIT_QUEUES: tuple[str, ...] = (
    "mall.order.cancel",
    "mall.order.cancel.dlq",
    "mall.seckill.cancel",
    "mall.seckill.cancel.dlq",
)
DEFAULT_RABBIT_VHOST = "/mall"

#: ES 观察的显式索引白名单（⛔ 通配符/任意索引；按本机现读的六索引点名）。
DEFAULT_ES_INDICES: tuple[str, ...] = (
    "pms",
    "ai_product_vector",
    "ai_comment_vector",
    "ai_faq_vector",
)


def _now() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc)


def _iso(value: dt.datetime | None = None) -> str:
    return (value or _now()).astimezone(dt.timezone.utc).isoformat(timespec="milliseconds")


def _parse_time(value) -> dt.datetime | None:
    if isinstance(value, dt.datetime):
        return value
    if not isinstance(value, str) or not value.strip():
        return None
    text = value.strip().replace("Z", "+00:00")
    try:
        return dt.datetime.fromisoformat(text)
    except ValueError:
        for fmt in ("%Y-%m-%d %H:%M:%S.%f", "%Y-%m-%d %H:%M:%S"):
            try:
                return dt.datetime.strptime(text, fmt)
            except ValueError:
                continue
    return None


@dataclasses.dataclass(frozen=True)
class Observation:
    """一条来源观察；字段与 `ops_observation_snapshot` 一一对应。"""

    source: str
    observed_at: str
    completeness: str
    error_code: str | None = None
    error_message: str | None = None
    freshness_seconds: int | None = None
    object_type: str | None = None
    object_id: str | None = None
    order_id: int | None = None
    metrics: dict[str, Any] | None = None
    collector_version: str = COLLECTOR_VERSION

    def row(self) -> dict[str, Any]:
        epoch_ms = int(dt.datetime.fromisoformat(self.observed_at).timestamp() * 1000)
        observation_id = ":".join((
            self.source, self.object_type or "-", self.object_id or "-",
            self.collector_version, str(epoch_ms),
        ))
        return {
            "observation_id": observation_id[:191],
            "source": self.source,
            "object_type": self.object_type,
            "object_id": self.object_id,
            "order_id": self.order_id,
            "observed_at": self.observed_at,
            "freshness_seconds": self.freshness_seconds,
            "completeness": self.completeness,
            "error_code": self.error_code,
            "error_message": None if self.error_message is None else self.error_message[:255],
            "metrics": None if self.metrics is None else _json(self.metrics),
            "collector_version": self.collector_version,
        }

    @property
    def healthy(self) -> bool:
        return self.completeness == COMPLETE


def _json(value: Any) -> str:
    import json
    return json.dumps(value, ensure_ascii=False, default=str)


def not_configured(source: str, missing: str, *, object_type: str | None = None,
                   object_id: str | None = None, order_id: int | None = None) -> Observation:
    return Observation(source=source, observed_at=_iso(), completeness=NOT_CONFIGURED,
                       error_code="NOT_CONFIGURED", error_message=missing,
                       object_type=object_type, object_id=object_id, order_id=order_id,
                       metrics=None)


class RedisObserver:
    """秒杀库存的 Redis↔DB 只读对账（复用 admin 的 `/internal/seckill/stock/mismatches`）。

    这条口只回**活动场次里不一致的行**，不是"全库 key 扫描"：符合 §8 的"白名单库存/预占 key"。
    读不到总数是刻意的 —— 想把"没有不一致"说成"读了 N 个 key"就是在造读数。
    """

    source = "redis"

    def __init__(self, *, admin_base_url: str | None, internal_token: str | None,
                 limit: int = 50, timeout_seconds: float = 3.0) -> None:
        self.admin_base_url = (admin_base_url or "").rstrip("/")
        self.internal_token = internal_token or ""
        self.limit = max(1, min(int(limit), 200))
        self.timeout_seconds = timeout_seconds

    async def observe(self, client: httpx.AsyncClient, *,
                      order_id: int | None = None) -> Observation:
        if not self.admin_base_url or not self.internal_token:
            return not_configured(self.source,
                                  "缺 admin 基址或内部令牌（MALL_OPS_ADMIN_BASE_URL / mall.internal.token）",
                                  order_id=order_id)
        url = f"{self.admin_base_url}/internal/seckill/stock/mismatches"
        try:
            response = await asyncio.wait_for(
                client.get(url, params={"limit": self.limit},
                           headers={"X-Mall-Internal-Token": self.internal_token}),
                timeout=self.timeout_seconds)
        except asyncio.TimeoutError:
            return Observation(self.source, _iso(), UNAVAILABLE, "TIMEOUT",
                               f"对账口 {self.timeout_seconds}s 未返回", order_id=order_id)
        except Exception as exc:                      # 连接拒绝/DNS/协议错误都归"读不到"
            return Observation(self.source, _iso(), UNAVAILABLE, "TRANSPORT_ERROR",
                               type(exc).__name__, order_id=order_id)
        if response.status_code != 200:
            return Observation(self.source, _iso(), UNAVAILABLE, f"HTTP_{response.status_code}",
                               "对账口未成功返回", order_id=order_id)
        try:
            body = response.json()
            rows = body.get("data") or []
            if not isinstance(rows, list):
                raise TypeError("data 不是列表")
        except Exception as exc:
            return Observation(self.source, _iso(), PARTIAL, "PARSE_ERROR",
                               type(exc).__name__, order_id=order_id)
        by_reason: dict[str, int] = {}
        for row in rows:
            reason = str((row or {}).get("reason") or "UNKNOWN")
            by_reason[reason] = by_reason.get(reason, 0) + 1
        return Observation(
            self.source, _iso(), COMPLETE, metrics={
                "mismatch_count": len(rows),
                "by_reason": by_reason,
                "rows": rows[:20],
                "scope": "active-session-stock",
                "read_mode": "whitelist-readonly",
            }, order_id=order_id)


class RabbitMqObserver:
    """RabbitMQ 管理 API 的只读队列统计（ready/unacked/consumer/redelivery）。

    只 GET，不调 `basic.get`：消费业务消息会把消息从队列里拿走，那不是"观察"。
    单条消息状态无法由积压深度推出 —— 本观察只报队列级读数，⟂ 不声称某条消息成功/失败。
    """

    source = "rabbitmq"

    def __init__(self, *, mgmt_base_url: str | None, username: str | None, password: str | None,
                 queues: Sequence[str] = DEFAULT_RABBIT_QUEUES,
                 vhost: str = DEFAULT_RABBIT_VHOST,
                 timeout_seconds: float = 3.0) -> None:
        self.mgmt_base_url = (mgmt_base_url or "").rstrip("/")
        self.username = username or ""
        self.password = password or ""
        self.queues = tuple(queues)
        self.vhost = vhost
        self.timeout_seconds = timeout_seconds

    async def observe(self, client: httpx.AsyncClient, *,
                      order_id: int | None = None) -> Observation:
        if not self.mgmt_base_url or not self.username or not self.password:
            return not_configured(
                self.source,
                "缺 RabbitMQ 管理 API 只读凭据（MALL_OPS_RABBITMQ_MGMT_URL/USER/PASSWORD）",
                order_id=order_id)
        auth = httpx.BasicAuth(self.username, self.password)
        queue_rows: list[dict[str, Any]] = []
        errors: list[str] = []
        for queue in self.queues:
            path = f"{self.mgmt_base_url}/api/queues/{quote(self.vhost, safe='')}/{quote(queue, safe='')}"
            try:
                response = await asyncio.wait_for(
                    client.get(path, auth=auth), timeout=self.timeout_seconds)
            except asyncio.TimeoutError:
                errors.append(f"{queue}:TIMEOUT")
                continue
            except Exception as exc:
                errors.append(f"{queue}:{type(exc).__name__}")
                continue
            if response.status_code == 404:
                queue_rows.append({"queue": queue, "state": "not_found"})
                continue
            if response.status_code != 200:
                errors.append(f"{queue}:HTTP_{response.status_code}")
                continue
            try:
                stats = response.json()
            except Exception:
                errors.append(f"{queue}:PARSE_ERROR")
                continue
            message_stats = stats.get("message_stats") or {}
            queue_rows.append({
                "queue": queue,
                "state": "present",
                "messages": stats.get("messages"),
                "messages_ready": stats.get("messages_ready"),
                "messages_unacknowledged": stats.get("messages_unacknowledged"),
                "consumers": stats.get("consumers"),
                "redeliveries": message_stats.get("redeliver_get"),
            })
        if errors and not queue_rows:
            return Observation(self.source, _iso(), UNAVAILABLE, "QUEUE_READ_FAILED",
                               ";".join(errors)[:255], order_id=order_id)
        completeness = PARTIAL if errors or any(r["state"] != "present" for r in queue_rows) else COMPLETE
        return Observation(self.source, _iso(), completeness,
                           None if completeness == COMPLETE else "QUEUE_PARTIAL",
                           None if completeness == COMPLETE else ";".join(errors)[:255] or "队列缺失",
                           metrics={"queues": queue_rows, "vhost": self.vhost,
                                    "read_mode": "management-api-readonly"},
                           order_id=order_id)


class ElasticsearchObserver:
    """ES 显式白名单索引的 health/count/stats（不开放任意 DSL，不混知识与日志索引）。"""

    source = "elasticsearch"

    def __init__(self, *, es_base_url: str | None, indices: Sequence[str] = DEFAULT_ES_INDICES,
                 timeout_seconds: float = 3.0) -> None:
        self.es_base_url = (es_base_url or "").rstrip("/")
        self.indices = tuple(indices)
        self.timeout_seconds = timeout_seconds

    async def observe(self, client: httpx.AsyncClient, *,
                      order_id: int | None = None) -> Observation:
        if not self.es_base_url or not self.indices:
            return not_configured(self.source, "缺 ES 基址或索引白名单",
                                  order_id=order_id)
        rows: list[dict[str, Any]] = []
        errors: list[str] = []
        for index in self.indices:
            count_url = f"{self.es_base_url}/{quote(index, safe='')}/_count"
            stats_url = f"{self.es_base_url}/{quote(index, safe='')}/_stats/search"
            try:
                count_resp = await asyncio.wait_for(client.get(count_url),
                                                    timeout=self.timeout_seconds)
                stats_resp = await asyncio.wait_for(client.get(stats_url),
                                                    timeout=self.timeout_seconds)
            except asyncio.TimeoutError:
                errors.append(f"{index}:TIMEOUT")
                continue
            except Exception as exc:
                errors.append(f"{index}:{type(exc).__name__}")
                continue
            if count_resp.status_code == 404:
                rows.append({"index": index, "state": "not_found"})
                continue
            if count_resp.status_code != 200:
                errors.append(f"{index}:HTTP_{count_resp.status_code}")
                continue
            try:
                count_body = count_resp.json()
                stats_body = stats_resp.json() if stats_resp.status_code == 200 else {}
                search = ((stats_body.get("_all") or {}).get("total") or {}).get("search") or {}
                rows.append({
                    "index": index,
                    "state": "present",
                    "docs_count": count_body.get("count"),
                    "search_query_total": search.get("query_total"),
                    "search_query_time_ms": search.get("query_time_in_millis"),
                })
            except Exception:
                errors.append(f"{index}:PARSE_ERROR")
        if errors and not rows:
            return Observation(self.source, _iso(), UNAVAILABLE, "INDEX_READ_FAILED",
                               ";".join(errors)[:255], order_id=order_id)
        completeness = PARTIAL if errors or any(r["state"] != "present" for r in rows) else COMPLETE
        return Observation(self.source, _iso(), completeness,
                           None if completeness == COMPLETE else "INDEX_PARTIAL",
                           None if completeness == COMPLETE else ";".join(errors)[:255] or "索引缺失",
                           metrics={"indices": rows, "read_mode": "explicit-whitelist"},
                           order_id=order_id)


class MysqlObserver:
    """MySQL 侧的事实新鲜度：只查本单已落库的事实/消息条数与最近观察时刻。

    这是"业务事实已经落库多少"的读数，不是业务本身的状态；⛔ 不在这里补查订单表做第二套口径。
    """

    source = "mysql"

    def __init__(self, *, db_query, order_id: int | None, timeout_seconds: float = 3.0) -> None:
        self.db_query = db_query
        self.order_id = order_id
        self.timeout_seconds = timeout_seconds

    async def observe(self, client: httpx.AsyncClient, *,
                      order_id: int | None = None) -> Observation:
        target = order_id if order_id is not None else self.order_id
        if target is None:
            # 订单级观察才有 MySQL 读面；没有订单时不伪造一个"0 条"
            return Observation(self.source, _iso(), NOT_APPLICABLE, "ORDER_REQUIRED",
                               "MySQL 观察按订单进行；本轮未给 order_id")
        if self.db_query is None:
            return not_configured(self.source, "未注入只读库访问", order_id=target)
        try:
            facts = await asyncio.wait_for(
                asyncio.to_thread(self.db_query,
                                  "SELECT COUNT(*) AS fact_count, MAX(observed_at) AS last_observed_at"
                                  " FROM ops_trade_fact WHERE order_id = %(order_id)s",
                                  {"order_id": target}),
                timeout=self.timeout_seconds)
            messages = await asyncio.wait_for(
                asyncio.to_thread(self.db_query,
                                  "SELECT COUNT(*) AS attempt_count FROM ops_message_attempt"
                                  " WHERE order_id = %(order_id)s",
                                  {"order_id": target}),
                timeout=self.timeout_seconds)
        except asyncio.TimeoutError:
            return Observation(self.source, _iso(), UNAVAILABLE, "TIMEOUT",
                               f"库查询 {self.timeout_seconds}s 未返回", order_id=target)
        except Exception as exc:
            code = "FORBIDDEN" if "denied" in str(exc).lower() else "DB_ERROR"
            return Observation(self.source, _iso(), UNAVAILABLE, code,
                               type(exc).__name__, order_id=target)
        fact_row = (facts or [{}])[0] if isinstance(facts, list) else {}
        message_row = (messages or [{}])[0] if isinstance(messages, list) else {}
        last_observed = fact_row.get("last_observed_at")
        freshness = None
        if isinstance(last_observed, str):
            last_observed = _parse_time(last_observed)
        if isinstance(last_observed, dt.datetime):
            aware = last_observed if last_observed.tzinfo else last_observed.replace(tzinfo=dt.timezone.utc)
            freshness = max(0, int((_now() - aware).total_seconds()))
        return Observation(self.source, _iso(), COMPLETE, order_id=target,
                           freshness_seconds=freshness,
                           object_type="order", object_id=str(target),
                           metrics={"trade_fact_count": fact_row.get("fact_count"),
                                    "message_attempt_count": message_row.get("attempt_count"),
                                    "last_fact_observed_at": str(last_observed) if last_observed else None})


async def collect(observers: Iterable[Any], *, client: httpx.AsyncClient,
                  order_id: int | None = None) -> list[Observation]:
    """并发跑一轮观察；单个来源抛异常折成 unavailable，⛔ 吞掉整轮。"""
    items = list(observers)
    results = await asyncio.gather(
        *[observer.observe(client, order_id=order_id) for observer in items],
        return_exceptions=True)
    out: list[Observation] = []
    for observer, result in zip(items, results):
        if isinstance(result, BaseException):
            out.append(Observation(getattr(observer, "source", "unknown"), _iso(), UNAVAILABLE,
                                   "COLLECTOR_ERROR", type(result).__name__))
        else:
            out.append(result)
    return out


def build_observers(*, admin_base_url: str | None, internal_token: str | None,
                    rabbit_mgmt_url: str | None, rabbit_user: str | None,
                    rabbit_password: str | None, es_base_url: str | None,
                    db_query=None, order_id: int | None,
                    sources: Sequence[str] | None = None) -> list[Any]:
    """按来源名装观察器；未点名的来源不装（⛔ 用"没装"冒充"读了是 0"）。"""
    wanted = set(sources or ("redis", "rabbitmq", "elasticsearch", "mysql"))
    observers: list[Any] = []
    if "redis" in wanted:
        observers.append(RedisObserver(admin_base_url=admin_base_url, internal_token=internal_token))
    if "rabbitmq" in wanted:
        observers.append(RabbitMqObserver(mgmt_base_url=rabbit_mgmt_url,
                                          username=rabbit_user, password=rabbit_password))
    if "elasticsearch" in wanted:
        observers.append(ElasticsearchObserver(es_base_url=es_base_url))
    if "mysql" in wanted:
        observers.append(MysqlObserver(db_query=db_query, order_id=order_id))
    return observers
