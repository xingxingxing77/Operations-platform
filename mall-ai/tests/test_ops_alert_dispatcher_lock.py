# -*- coding: utf-8 -*-
"""告警分发器的多实例互斥判据：抢到命名锁才跑本轮，抢不到跳过，释放失败不致命。

对应 `jobs/ops_alert_dispatcher.py` 的 `try_acquire_dispatch_lock` / `release_dispatch_lock`。
真库路径（GET_LOCK 在 MySQL 里的行为）归活体冒烟；本文件用假连接验证调用形状与分支。
"""

from __future__ import annotations

from jobs import ops_alert_dispatcher as dispatcher


class _Cursor:
    def __init__(self, calls, result=None, fail=False):
        self._calls = calls
        self._result = result
        self._fail = fail

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def execute(self, sql, args=None):
        if self._fail:
            raise RuntimeError("connection lost")
        self._calls.append((sql, args))

    def fetchone(self):
        return self._result


class _Conn:
    def __init__(self, result=None, fail=False):
        self.calls: list = []
        self._result = result
        self._fail = fail

    def cursor(self):
        return _Cursor(self.calls, self._result, self._fail)


def test_acquire_returns_true_when_lock_granted():
    conn = _Conn(result={"ok": 1})
    assert dispatcher.try_acquire_dispatch_lock(conn) is True
    sql, args = conn.calls[0]
    assert "GET_LOCK" in sql
    assert args == (dispatcher.DISPATCH_LOCK_NAME,)


def test_acquire_returns_false_when_another_instance_holds_lock():
    conn = _Conn(result={"ok": 0})
    assert dispatcher.try_acquire_dispatch_lock(conn) is False


def test_missing_row_is_treated_as_not_acquired():
    """取不到结果行 = 拿不到发放权（失败拒绝，⛔ 默认放行）。"""
    conn = _Conn(result=None)
    assert dispatcher.try_acquire_dispatch_lock(conn) is False


def test_release_executes_release_lock():
    conn = _Conn(result={"ok": 1})
    dispatcher.release_dispatch_lock(conn)
    sql, args = conn.calls[0]
    assert "RELEASE_LOCK" in sql
    assert args == (dispatcher.DISPATCH_LOCK_NAME,)


def test_release_failure_is_swallowed():
    """连接已断时释放失败可接受：锁随连接关闭自动释放，只记告警。"""
    conn = _Conn(fail=True)
    dispatcher.release_dispatch_lock(conn)  # 不抛
