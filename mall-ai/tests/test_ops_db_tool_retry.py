# -*- coding: utf-8 -*-
"""只读 DB 工具的重试判据：临时错误补一枪、确定性错误不重试、停止异常不吞。

对应 `app/tools/ops_tools.py` 的 `_db_query_with_retry`：
- 连接类/并发类错误（2003/2006/2013/1205/1213…）最多尝试 2 次，信封 `attempts` 报真数；
- SQL 写错/对象不存在/无权限这类确定性错误只尝试 1 次（重发不会变结论）；
- `BudgetExhausted` / 取消信号原样上抛，绝不重试。
"""

from __future__ import annotations

import asyncio

import pymysql
import pytest

from app import ops_state
from app.tools import ops_tools

ORDER_PARAMS = {"order_id": 1}


def _tool(db_query):
    return ops_tools._db_readonly_tool("order_snapshot", "A", db_query, None, None)


def _run(tool, params=None):
    return asyncio.run(tool(dict(params or ORDER_PARAMS)))


def test_transient_error_retries_once_and_reports_attempts():
    calls = []

    def db_query(sql, params):
        calls.append(params)
        if len(calls) == 1:
            raise pymysql.err.OperationalError(2013, "Lost connection to MySQL server")
        return [{"id": 1}]

    out = _run(_tool(db_query))
    assert out["ok"] is True
    assert out["attempts"] == 2
    assert len(calls) == 2


def test_transient_error_twice_stays_failed_with_attempts():
    calls = []

    def db_query(sql, params):
        calls.append(params)
        raise pymysql.err.OperationalError(2003, "Can't connect to MySQL server")

    out = _run(_tool(db_query))
    assert out["ok"] is False
    assert out["reason"] == "db-error:OperationalError"
    assert out["attempts"] == 2
    assert len(calls) == 2


def test_deterministic_error_is_not_retried():
    calls = []

    def db_query(sql, params):
        calls.append(params)
        raise pymysql.err.ProgrammingError(1064, "You have an error in your SQL syntax")

    out = _run(_tool(db_query))
    assert out["ok"] is False
    assert out["attempts"] == 1
    assert len(calls) == 1


def test_interface_error_counts_as_transient():
    calls = []

    def db_query(sql, params):
        calls.append(params)
        if len(calls) == 1:
            raise pymysql.err.InterfaceError(0, "connection closed")
        return [{"id": 1}]

    out = _run(_tool(db_query))
    assert out["ok"] is True
    assert out["attempts"] == 2
    assert len(calls) == 2


def test_budget_exhausted_is_not_retried_and_propagates():
    calls = []

    def db_query(sql, params):
        calls.append(params)
        raise ops_state.BudgetExhausted("BUDGET_EXCEEDED", "no budget")

    with pytest.raises(ops_state.BudgetExhausted):
        _run(_tool(db_query))
    assert len(calls) == 1
