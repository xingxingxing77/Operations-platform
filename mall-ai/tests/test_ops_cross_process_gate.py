# -*- coding: utf-8 -*-
"""跨进程共享模型并发闸（MySQL 命名锁）：两个连接（≈两个进程）在 limit=1 下必须串行。"""
from __future__ import annotations

import asyncio

from app import ops_concurrency


class _LockServer:
    def __init__(self):
        self.held = set()


class _Cursor:
    def __init__(self, server):
        self.server = server
        self.result = 0

    def execute(self, sql, params=None):
        if "GET_LOCK" in sql:
            name = params[0]
            self.result = 1 if name not in self.server.held else 0
            if self.result:
                self.server.held.add(name)
        elif "RELEASE_LOCK" in sql:
            self.server.held.discard(params[0])
            self.result = 1

    def fetchone(self):
        return {"ok": self.result}

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _Conn:
    def __init__(self, server):
        self.server = server

    def cursor(self):
        return _Cursor(self.server)

    def close(self):
        pass


def test_db_gate_serializes_calls_from_two_connections(monkeypatch):
    server = _LockServer()
    monkeypatch.setattr(ops_concurrency.db_ops, "open_writer", lambda cfg: _Conn(server))
    gate = ops_concurrency.DbModelCallGate(object(), 1)
    events: list[tuple[str, str]] = []

    async def call(tag: str):
        async def executor(messages):
            events.append((tag, "start"))
            await asyncio.sleep(0.05)
            events.append((tag, "end"))
            return tag
        return await gate.wrap(executor)("x")

    async def main():
        await asyncio.gather(call("a"), call("b"))

    asyncio.run(main())
    tags = [tag for tag, _ in events]
    assert tags in (["a", "a", "b", "b"], ["b", "b", "a", "a"]), events
