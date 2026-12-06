# -*- coding: utf-8 -*-
"""共享限流器（`MySqlMemberRateLimiter` + `MySqlRateBucketStore` + 工厂）的判据。

不连真库：store 用假件验证"多实例共享同一份计数"与失败策略；
SQL 形状用假连接验证（表名 / LAST_INSERT_ID 原子自增 / 有界清理）。
"""

from __future__ import annotations

from types import SimpleNamespace

import pytest

from app.rate_limit import (MemberRateLimiter, MySqlMemberRateLimiter, MySqlRateBucketStore,
                            build_member_limiter)

GOOD_YAML = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: step-3.5-flash
    portal:
      base-url: http://127.0.0.1:8085
"""
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}


class _FakeBucketStore:
    """模拟共享计数表：所有 limiter 实例看到同一份计数（真实部署里由数据库保证）。"""

    def __init__(self) -> None:
        self.counts: dict[tuple[int, int], int] = {}
        self.fail: Exception | None = None

    def hit(self, member_id: int, window_seconds: int) -> tuple[int, int]:
        if self.fail is not None:
            raise self.fail
        key = (int(member_id), int(window_seconds))
        self.counts[key] = self.counts.get(key, 0) + 1
        return self.counts[key], 30


def test_two_instances_share_one_counter_and_reject_at_limit():
    store = _FakeBucketStore()
    first = MySqlMemberRateLimiter(store, max_requests=2, window_seconds=60.0)
    second = MySqlMemberRateLimiter(store, max_requests=2, window_seconds=60.0)

    assert first.try_acquire(7).allowed is True
    assert second.try_acquire(7).allowed is True     # 另一个实例看到同一份计数
    third = first.try_acquire(7)
    assert third.allowed is False
    assert third.reason == "member-rpm-limited"
    assert third.count == 2, "拒绝时 count 报已放行次数（与内存版同口径）"
    assert third.retry_after_seconds > 0


def test_members_are_independent_buckets():
    store = _FakeBucketStore()
    limiter = MySqlMemberRateLimiter(store, max_requests=1, window_seconds=60.0)
    assert limiter.try_acquire(1).allowed is True
    assert limiter.try_acquire(2).allowed is True
    assert limiter.try_acquire(1).allowed is False


def test_store_failure_fails_closed_by_default():
    store = _FakeBucketStore()
    store.fail = RuntimeError("db down")
    limiter = MySqlMemberRateLimiter(store, max_requests=2, window_seconds=60.0)
    decision = limiter.try_acquire(7)
    assert decision.allowed is False
    assert decision.reason == "rate-limit-store-unavailable"


def test_store_failure_can_be_configured_to_fail_open():
    store = _FakeBucketStore()
    store.fail = RuntimeError("db down")
    limiter = MySqlMemberRateLimiter(store, max_requests=2, window_seconds=60.0, fail_open=True)
    decision = limiter.try_acquire(7)
    assert decision.allowed is True
    assert decision.reason == "store-unavailable-fail-open"


def test_disarmed_limiter_never_touches_store():
    store = _FakeBucketStore()
    store.fail = RuntimeError("should not be called")
    limiter = MySqlMemberRateLimiter(store, max_requests=0)
    decision = limiter.try_acquire(7)
    assert decision.allowed is True and decision.reason == "off"


def test_stats_shape_reports_backend():
    limiter = MySqlMemberRateLimiter(_FakeBucketStore(), max_requests=20, window_seconds=60.0)
    stats = limiter.stats()
    assert stats["backend"] == "mysql" and stats["max_requests"] == 20


def test_factory_memory_backend_keeps_old_limiter():
    settings = SimpleNamespace(rate_limit_backend="memory", member_requests_per_minute=20,
                               rate_limit_window_seconds=60.0)
    limiter = build_member_limiter(settings)
    assert isinstance(limiter, MemberRateLimiter)
    assert limiter.armed is True


def test_factory_rejects_unknown_backend():
    settings = SimpleNamespace(rate_limit_backend="redis", member_requests_per_minute=20,
                               rate_limit_window_seconds=60.0)
    with pytest.raises(ValueError, match="未知限流后端"):
        build_member_limiter(settings)


def test_parse_config_reads_rate_limit_backend_keys():
    from app.config import parse_config
    yaml = GOOD_YAML + """    rate-limit:
      backend: mysql
      fail-open: true
"""
    settings = parse_config(yaml, env=ENV_OK)
    assert settings.rate_limit_backend == "mysql"
    assert settings.rate_limit_fail_open is True


def test_parse_config_defaults_to_memory_and_fail_closed():
    from app.config import parse_config
    settings = parse_config(GOOD_YAML, env=ENV_OK)
    assert settings.rate_limit_backend == "memory"
    assert settings.rate_limit_fail_open is False


class _Cursor:
    def __init__(self, conn):
        self._conn = conn
        self.result = None

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def execute(self, sql, args=None):
        self._conn.calls.append((sql, args))
        if "SELECT LAST_INSERT_ID()" in sql:
            self.result = {"n": self._conn.next_count, "remain": 12}

    def fetchone(self):
        return self.result


class _Conn:
    def __init__(self, next_count=1, fail_delete=False):
        self.calls: list = []
        self.next_count = next_count
        self.fail_delete = fail_delete
        self.closed = False

    def cursor(self):
        return _Cursor(self)

    def close(self):
        self.closed = True


def test_store_sql_uses_atomic_upsert_and_reads_back_count():
    conn = _Conn(next_count=5)
    store = MySqlRateBucketStore(object(), conn_factory=lambda _cfg: conn, rand=lambda: 1.0)
    count, remain = store.hit(7, 60)
    assert (count, remain) == (5, 12)
    insert_sql, insert_args = conn.calls[0]
    assert "INSERT INTO ops_ai_rate_bucket" in insert_sql
    assert "ON DUPLICATE KEY UPDATE" in insert_sql and "LAST_INSERT_ID(request_count + 1)" in insert_sql
    assert insert_args == (7, 60, 60)
    select_sql, _ = conn.calls[1]
    assert "SELECT LAST_INSERT_ID()" in select_sql
    assert conn.closed is True


def test_store_lazy_cleanup_is_bounded_and_swallowed():
    conn = _Conn(fail_delete=True)
    store = MySqlRateBucketStore(object(), conn_factory=lambda _cfg: conn, rand=lambda: 0.0)
    count, remain = store.hit(7, 60)     # 清理抛错不影响本次限流读数
    assert (count, remain) == (1, 12)
    delete_sql, delete_args = conn.calls[2]
    assert "DELETE FROM ops_ai_rate_bucket" in delete_sql and "LIMIT 1000" in delete_sql
    assert delete_args == (24 * 3600,)
