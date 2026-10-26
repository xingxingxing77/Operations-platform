# -*- coding: utf-8 -*-
"""L2b 共享模型调用并发闸（进程内）。

对应补课线 L2 §6.1 的并发许可要求：
- 许可加在**共享 executor 调用边界**：协调器、调查员（Send 并行扇出）、分析师、规划师、
  补查轮的全部模型调用都经过同一枚闸，而不是只限制 Send 扇出；
- **同进程所有 run 共用**：闸实例由 worker（或 CLI main）创建一份，注入每一次
  `run_diagnosis` 调用；run 之间不各持私有配额；
- 等待许可消耗该 run 的既有 deadline（run 的 300 秒是墙钟，本闸不重置任何计时）；
- 取消/失租在等待前后都检查：命中即抛 `RunCancelled` 交作业侧收敛终态，
  ⛔ 拿着许可再发调用；
- `ModelCallGate` 是**进程内**闸（asyncio 信号量）；`DbModelCallGate` 用 MySQL
  命名锁（GET_LOCK，连接级持有）提供**跨进程**总量许可；worker 默认走后者
  （`mall.ops.diagnosis.cross-process-gate=true`），DB 不可用时 fail-closed，
  ⛔ 不静默退回进程内闸冒充全局上限。

默认容量 2（补课线固定验收档：「初始同时 1 个 run、进程级最多 2 个模型请求」），
经 `mall.ops.diagnosis.max-model-call-concurrency` 配置。
"""

from __future__ import annotations

import asyncio
from typing import Callable

from app import db_ops, ops_state

#: 等待许可时轮询取消位的间隔（秒）；等待本身不重置 run 的墙钟 deadline
_POLL_SECONDS = 0.2


class DbModelCallGate:
    """跨进程共享闸：N 个 MySQL 命名锁（GET_LOCK，连接级持有）。

    与 `ModelCallGate` 同一 `wrap` 接口；区别是许可在 MySQL 服务端原子分配，
    多 worker 进程共用同一组锁名 ⇒ 真正的总量上限。持锁连接在调用期间保持打开，
    释放即 `RELEASE_LOCK` + close；连接失败 fail-closed（⛔ 不静默退回进程内闸
    冒充全局上限）。
    """

    def __init__(self, cfg, limit: int, *, prefix: str = "mall.ops.model_gate") -> None:
        limit = int(limit)
        if limit < 1:
            raise ValueError(f"并发许可必须 ≥ 1（实得 {limit}）")
        self._cfg = cfg
        self._limit = limit
        self._prefix = prefix
        self.in_flight = 0
        self.max_observed = 0

    @staticmethod
    def _get_lock(conn, name: str) -> bool:
        with conn.cursor() as cur:
            cur.execute("SELECT GET_LOCK(%s, 0) AS ok", (name,))
            row = cur.fetchone() or {}
        return int(row.get("ok") or 0) == 1

    @staticmethod
    def _release_lock(conn, name: str) -> None:
        try:
            with conn.cursor() as cur:
                cur.execute("SELECT RELEASE_LOCK(%s) AS ok", (name,))
                cur.fetchone()
        finally:
            try:
                conn.close()
            except Exception:  # noqa: BLE001 —— 释放失败留给连接关闭/MySQL 会话结束
                pass

    def _try_acquire(self):
        conn = db_ops.open_writer(self._cfg)
        try:
            for i in range(self._limit):
                name = f"{self._prefix}:{i}"
                if self._get_lock(conn, name):
                    return conn, name
        except Exception:
            conn.close()
            raise
        conn.close()
        return None

    async def _acquire(self, cancel_check: Callable[[], bool] | None):
        while True:
            ops_state.check_cancelled(cancel_check)
            got = await asyncio.to_thread(self._try_acquire)
            if got is not None:
                return got
            await asyncio.sleep(_POLL_SECONDS)

    def wrap(self, executor: Callable, *, cancel_check: Callable[[], bool] | None = None) -> Callable:
        async def gated(messages):
            ops_state.check_cancelled(cancel_check)
            conn, name = await self._acquire(cancel_check)
            self.in_flight += 1
            try:
                ops_state.check_cancelled(cancel_check)
                self.max_observed = max(self.max_observed, self.in_flight)
                return await executor(messages)
            finally:
                self.in_flight -= 1
                await asyncio.to_thread(self._release_lock, conn, name)

        return gated


def build_call_gate(settings):
    """按配置选闸：默认跨进程（MySQL 命名锁）；显式关闭才退回进程内闸。"""
    limit = int(getattr(settings, "ops_diag_max_model_call_concurrency", 2) or 2)
    if bool(getattr(settings, "ops_diag_cross_process_gate", True)):
        cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                       database=settings.ops_db_name)
        return DbModelCallGate(cfg, limit)
    return ModelCallGate(limit)


class ModelCallGate:
    """进程内共享的模型调用并发闸。`wrap(executor)` 产出闸版 executor；异常路径保证释放许可。"""

    def __init__(self, limit: int) -> None:
        limit = int(limit)
        if limit < 1:
            raise ValueError(f"并发许可必须 ≥ 1（实得 {limit}）")
        self._limit = limit
        self._sem = asyncio.Semaphore(limit)
        #: 当前在飞的调用数（观测读数；测试断言「同进程共享」与运维观测共用）
        self.in_flight = 0
        #: 历史峰值（进程生命周期内单调；重启归零——与「重启归 closed」同一诚实口径）
        self.max_observed = 0

    async def _acquire(self, cancel_check: Callable[[], bool] | None) -> None:
        """取许可；等待期间持续观测取消位（先阻止新调用，再取消本地等待）。"""
        while True:
            ops_state.check_cancelled(cancel_check)
            try:
                await asyncio.wait_for(self._sem.acquire(), timeout=_POLL_SECONDS)
                return
            except asyncio.TimeoutError:
                continue

    def wrap(self, executor: Callable, *, cancel_check: Callable[[], bool] | None = None) -> Callable:
        """包出闸版 executor：等许可 → 调用 → 释放（含异常/取消/预算路径，finally 保证）。"""

        async def gated(messages):
            ops_state.check_cancelled(cancel_check)
            await self._acquire(cancel_check)
            self.in_flight += 1
            try:
                # 拿到许可后再查一次：排队等待期间可能已取消/失租
                ops_state.check_cancelled(cancel_check)
                self.max_observed = max(self.max_observed, self.in_flight)
                return await executor(messages)
            finally:
                self.in_flight -= 1
                self._sem.release()

        return gated
