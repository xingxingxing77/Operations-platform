# -*- coding: utf-8 -*-
"""MallOps 常驻诊断消费端（补课线 L0b）。

职责边界：
- 扫描 QUEUED 候选 → 先取执行容量 → 交 `run_diagnosis` 做 CAS 领取；只领到的任务才创建 executor。
- 排队到期（op=5）与崩溃恢复（op=3+4）独立于长任务扫描：忙着一个 run 时仍能收敛其他残留。
- 心跳/租约失败由 `run_diagnosis` 侧停新调用；本文件只负责调度与退出。
- 不自动重跑崩溃图；不把竞争当失败；不在 HTTP 请求里启动常驻循环。

用法：
  python -m jobs.ops_worker                 # 常驻
  python -m jobs.ops_worker --once          # 单轮维护（扫描+恢复+至多一个领取，等它跑完）
  python -m jobs.ops_worker --max-concurrent 1 --scan-interval 5 --stop-timeout 30
"""

from __future__ import annotations

import argparse
import asyncio
import dataclasses
import json
import logging
import signal
import uuid
from dataclasses import dataclass
from typing import Callable

from app import db_ops, tracing
from app.ops_concurrency import build_call_gate
from jobs import ops_diagnose

LOGGER = logging.getLogger("mall-ai.ops_worker")

DEFAULT_SCAN_INTERVAL_SECONDS = 5
DEFAULT_MAX_CONCURRENT = 1
DEFAULT_STOP_TIMEOUT_SECONDS = 30
#: `--once` 是「领一个、等它跑完」：等待上限要覆盖单 run 执行期限（300s）+ 收口余量，
#: ⛔ 沿用 30s 停止超时会把正在跑的 run 半路取消（2026-10-26 真机现证 run 停在 RUNNING）。
ONCE_DRAIN_TIMEOUT_SECONDS = 330
BATCH_LIMIT = 50

#: 阶段 0 冻结的 run 表新列；启动时逐列核对，缺一列就 fail-loud（⛔ 拿旧 schema 起 worker）
REQUIRED_RUN_COLUMNS = (
    "queue_deadline_at", "started_at", "deadline_at", "convergence_deadline_at",
    "terminal_reason", "snapshot_version", "plan_generation_status", "plan_generation_reason",
    # L1c：worker 读触发 traceparent 写 ops_trace_link（缺列 ⇒ load_run 直接报错）
    "trace_id",
)


@dataclass(frozen=True)
class WorkerCandidates:
    """一轮扫描的三组候选（只读；真正领取/收口由过程在锁内裁决）。"""

    claimable: list[int]
    queue_expired: list[int]
    recoverable: list[int]


def process_owner(base: str) -> str:
    """进程身份 = 配置身份 + 本次启动随机标识；⛔ 只复用固定名称/PID。"""
    return f"{base.strip()}-{uuid.uuid4().hex[:8]}"


def validate_worker_id(settings) -> str:
    if not str(getattr(settings, "ops_worker_id", "") or "").strip():
        raise RuntimeError("缺配置 mall.ops.worker-id：worker 必须有唯一进程身份")
    return process_owner(settings.ops_worker_id)


def _db_config(settings) -> db_ops.DbConfig:
    return db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                    database=settings.ops_db_name)


def validate_schema(settings) -> None:
    """启动自检：schema 新列 + 生命周期过程 + 读写账号连通性。缺项 fail-loud，不打印口令。"""
    cfg = _db_config(settings)
    conn = db_ops.open_reader(cfg)
    try:
        with conn.cursor() as cur:
            placeholders = ",".join(["%s"] * len(REQUIRED_RUN_COLUMNS))
            cur.execute(
                "SELECT COUNT(*) AS n FROM information_schema.columns"
                " WHERE table_schema = %s AND table_name = 'ops_diagnosis_run'"
                f" AND column_name IN ({placeholders})",
                (settings.ops_db_name, *REQUIRED_RUN_COLUMNS))
            found = int(cur.fetchone()["n"])
            if found != len(REQUIRED_RUN_COLUMNS):
                raise RuntimeError(
                    f"schema 未升级：ops_diagnosis_run 缺 {len(REQUIRED_RUN_COLUMNS) - found} 列"
                    "（先执行 document/sql/upgrade-ops-l0-lifecycle.sql）")
    finally:
        conn.close()
    writer = db_ops.open_writer(cfg)
    try:
        with writer.cursor() as cur:
            # 🔴 过程可见性按账号过滤：reader 只有 SELECT 没有 EXECUTE ⇒ information_schema.routines
            #    对它隐藏过程（2026-10-26 真机现证 worker 被误判「缺过程」）。用 writer 连接做这项自检。
            cur.execute(
                "SELECT COUNT(*) AS n FROM information_schema.routines"
                " WHERE routine_schema = %s AND routine_name = 'ops_run_lifecycle'",
                (settings.ops_db_name,))
            if int(cur.fetchone()["n"]) != 1:
                raise RuntimeError("缺过程 ops_run_lifecycle（先执行升级脚本）")
            cur.execute("SELECT 1 AS ok")
            cur.fetchone()
    finally:
        writer.close()


def _open_health(settings):
    """任务运行账写入器；DB 不可用时返回 None（worker 照常干活，巡检会看到 missing）。"""
    try:
        conn = db_ops.open_writer(_db_config(settings))
        return db_ops.JobHealthStore(conn)
    except Exception:   # noqa: BLE001
        LOGGER.warning("任务运行账未接（DB 不可用或口令缺失）", exc_info=True)
        return None


def query_candidates(settings) -> WorkerCandidates:
    """三组候选：排队到期、可恢复、可领取（最老优先）。只读连接。"""
    cfg = _db_config(settings)
    conn = db_ops.open_reader(cfg)
    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT id FROM ops_diagnosis_run"
                " WHERE status = 1 AND queue_deadline_at IS NOT NULL AND queue_deadline_at <= NOW()"
                " ORDER BY queue_deadline_at, id LIMIT %s", (BATCH_LIMIT,))
            expired = [int(r["id"]) for r in cur.fetchall()]
            cur.execute(
                "SELECT id FROM ops_diagnosis_run"
                " WHERE status IN (2, 6)"
                " AND ( (`lease_until` IS NOT NULL AND `lease_until` < NOW())"
                "    OR (`deadline_at` IS NOT NULL AND `deadline_at` <= NOW()) )"
                " ORDER BY id LIMIT %s", (BATCH_LIMIT,))
            recoverable = [int(r["id"]) for r in cur.fetchall()]
            cur.execute(
                "SELECT id FROM ops_diagnosis_run"
                " WHERE status = 1 AND queue_deadline_at IS NOT NULL AND queue_deadline_at > NOW()"
                " ORDER BY queue_deadline_at, id LIMIT %s", (BATCH_LIMIT,))
            claimable = [int(r["id"]) for r in cur.fetchall()]
    finally:
        conn.close()
    return WorkerCandidates(claimable=claimable, queue_expired=expired, recoverable=recoverable)


class DiagnosisWorker:
    """单进程调度器；所有重件（runtime / executor）由调用方注入，便于假件测试。"""

    def __init__(self, *, runtime, candidates_fn: Callable[[], WorkerCandidates],
                 executor_factory: Callable[[], Callable], usage_getter: Callable,
                 model_version: str, cancel_check_factory: Callable[[int], Callable],
                 max_concurrent: int = DEFAULT_MAX_CONCURRENT,
                 scan_interval: float = DEFAULT_SCAN_INTERVAL_SECONDS,
                 stop_timeout: float = DEFAULT_STOP_TIMEOUT_SECONDS,
                 stop_event: asyncio.Event | None = None,
                 health=None, instance_id: str = "",
                 call_gate=None, trace_settings=None, checkpointer=None,
                 length_retry_factory=None, length_retry_getter=None,
                 length_retry_max_output: int = 0) -> None:
        self._runtime = runtime
        self._candidates_fn = candidates_fn
        self._executor_factory = executor_factory
        self._usage_getter = usage_getter
        self._model_version = model_version
        self._cancel_check_factory = cancel_check_factory
        self._max_concurrent = max(1, int(max_concurrent))
        self._scan_interval = max(0.0, float(scan_interval))
        self._stop_timeout = max(0.0, float(stop_timeout))
        self._stop = stop_event if stop_event is not None else asyncio.Event()
        self._active: set[asyncio.Task] = set()
        self._health = health
        self._instance_id = instance_id or "ops-worker"
        # L2b：进程内共享模型调用并发闸 —— 同进程所有 run 注入**同一枚**实例
        #（None = 不设闸，测试旧路径保持原样；生产 worker 恒传）
        self._call_gate = call_gate
        # L1c：每个 run 由 `run_diagnosis` 开根 trace 并导出 Zipkin（None = 不导出）
        self._trace_settings = trace_settings
        # P2-1：AsyncSqliteSaver；传入则崩溃恢复按 checkpoint 续跑，否则退回 FAILED 收口
        self._checkpointer = checkpointer
        # R4c：截断自动补发（None/0 = 不启用，测试旧路径保持原样）
        self._length_retry_factory = length_retry_factory
        self._length_retry_getter = length_retry_getter
        self._length_retry_max_output = max(0, int(length_retry_max_output))

    @property
    def active_count(self) -> int:
        return len(self._active)

    def request_stop(self) -> None:
        self._stop.set()

    async def _run_claimed(self, run_id: int) -> None:
        try:
            result = await ops_diagnose.run_diagnosis(
                run_id, runtime=self._runtime,
                trace_settings=self._trace_settings,
                executor_factory=self._executor_factory,
                usage_getter=self._usage_getter,
                cancel_check=self._cancel_check_factory(run_id),
                model_version=self._model_version,
                call_gate=self._call_gate,
                length_retry_factory=self._length_retry_factory,
                length_retry_getter=self._length_retry_getter,
                length_retry_max_output=self._length_retry_max_output,
                checkpointer=self._checkpointer)
            LOGGER.info("诊断 run 结束：run_id=%s result=%s code=%s",
                        run_id, result.get("result"), result.get("code"))
        except Exception:   # noqa: BLE001 —— 单 run 失败只记日志；残留由恢复扫描收敛
            LOGGER.exception("诊断 run 执行异常（恢复扫描会收敛残留）：run_id=%s", run_id)

    async def _queue_timeout(self, run_id: int) -> dict:
        return await asyncio.to_thread(
            lambda: self._runtime.lifecycle(
                run_id=run_id, op=5, owner=self._runtime.worker_id,
                lease_seconds=self._runtime.lease_seconds, expect_fence=0,
                final_status=None, snapshot=None))

    async def _recover(self, run_id: int) -> dict:
        if self._checkpointer is None:
            return await asyncio.to_thread(
                ops_diagnose.recover_expired_run, run_id, runtime=self._runtime)
        return await ops_diagnose.resume_expired_run(
            run_id, runtime=self._runtime, checkpointer=self._checkpointer,
            trace_settings=self._trace_settings,
            executor_factory=self._executor_factory,
            usage_getter=self._usage_getter,
            cancel_check=self._cancel_check_factory(run_id),
            model_version=self._model_version, call_gate=self._call_gate,
            length_retry_factory=self._length_retry_factory,
            length_retry_getter=self._length_retry_getter,
            length_retry_max_output=self._length_retry_max_output)

    def _health_call(self, fn, *args, **kwargs) -> None:
        """心跳写失败只告警、不打死 worker；⛔ 静默吞掉（巡检会看到 stale）。"""
        if self._health is None:
            return
        try:
            fn(*args, **kwargs)
        except Exception:   # noqa: BLE001
            LOGGER.warning("任务心跳写入失败（worker 继续运行）", exc_info=True)

    async def run_once(self) -> dict:
        """一轮：排队到期 → 恢复 → （有容量时）尝试领取最老候选。长任务不阻塞本轮后续。"""
        if self._health is not None:
            self._health_call(self._health.mark_started, "ops_worker", self._instance_id)
        try:
            result = await self._run_once_inner()
        except Exception as exc:
            if self._health:
                self._health_call(self._health.mark_failure, "ops_worker", self._instance_id,
                                  type(exc).__name__)
            raise
        if self._health:
            self._health_call(self._health.mark_success, "ops_worker", self._instance_id,
                              backlog=result.get("backlog"))
        return result

    async def _run_once_inner(self) -> dict:
        candidates = await asyncio.to_thread(self._candidates_fn)
        timeout_results = []
        for run_id in candidates.queue_expired:
            timeout_results.append(await self._queue_timeout(run_id))
        recovery_results = []
        for run_id in candidates.recoverable:
            recovery_results.append(await self._recover(run_id))

        claimed: int | None = None
        # AG-P2 §5.5：无注册表降级态不领新 run（queue_expired / recoverable 收尾照旧）
        registry_unavailable = False
        try:
            from app.ops_registry import current_registry
            registry_unavailable = current_registry().source == "none"
        except Exception:  # noqa: BLE001 —— 注册表状态读不出时不阻断正常领取
            registry_unavailable = False
        if (not registry_unavailable and not self._stop.is_set()
                and len(self._active) < self._max_concurrent):
            for run_id in candidates.claimable:
                task = asyncio.create_task(self._run_claimed(run_id))
                self._active.add(task)
                task.add_done_callback(self._active.discard)
                claimed = run_id
                break
        return {
            "queue_timeout": [r.get("result_code") for r in timeout_results],
            "recovered": [r.get("result") for r in recovery_results],
            "claimed": claimed,
            "active": len(self._active),
            "backlog": len(candidates.claimable) + len(candidates.recoverable)
                       + len(candidates.queue_expired),
        }

    async def drain(self, timeout: float | None = None) -> None:
        """受控停止：等已领取任务到时限；仍未完成则取消本地执行（远端结果未知 ⇒ 留给恢复者）。

        `timeout` 缺省用构造时的停止超时；`--once` 传覆盖单 run 期限的值。
        """
        if not self._active:
            return
        done, pending = await asyncio.wait(
            self._active, timeout=self._stop_timeout if timeout is None else max(0.0, float(timeout)))
        for task in pending:
            task.cancel()
        if pending:
            await asyncio.gather(*pending, return_exceptions=True)

    async def run_forever(self) -> None:
        LOGGER.info("诊断 worker 起：owner=%s max_concurrent=%s interval=%.1fs",
                    self._runtime.worker_id, self._max_concurrent, self._scan_interval)
        while not self._stop.is_set():
            try:
                result = await self.run_once()
                if result.get("claimed") or result.get("recovered") or result.get("queue_timeout"):
                    LOGGER.info("worker 一轮：%s", result)
            except Exception:   # noqa: BLE001 —— 单轮失败不打死循环
                LOGGER.exception("worker 一轮失败（⛔ 循环继续）")
            try:
                await asyncio.wait_for(self._stop.wait(), timeout=self._scan_interval)
            except asyncio.TimeoutError:
                pass
        await self.drain()
        LOGGER.info("诊断 worker 停（停止事件置位）")


def _build_runtime(settings):
    """进程身份加随机后缀后构造 runtime；executor 延迟到领取后创建。"""
    owner = validate_worker_id(settings)
    own_settings = dataclasses.replace(settings, ops_worker_id=owner)
    return ops_diagnose._db_runtime(own_settings)


def _production_worker(settings, *, max_concurrent: int = DEFAULT_MAX_CONCURRENT,
                       scan_interval: float = DEFAULT_SCAN_INTERVAL_SECONDS,
                       stop_timeout: float = DEFAULT_STOP_TIMEOUT_SECONDS,
                       checkpointer=None) -> DiagnosisWorker:
    validate_schema(settings)
    runtime = _build_runtime(settings)
    holder: dict = {}

    def executor_factory():
        from app.main import app as product_app
        # ops 专用：max_retries=0 + 输出上限 1200 透传到真实请求（L2b）；AG-P3 用独立温度 0 的实例
        llm = getattr(product_app.state, "llm_ops", product_app.state.llm_no_retry)
        holder["llm"] = llm
        return ops_diagnose.stream_text_executor(
            llm, max_tokens=settings.ops_diag_max_output_tokens)

    def usage_getter():
        llm = holder.get("llm")
        return None if llm is None else getattr(llm, "last_usage", None)

    def cancel_check_factory(run_id: int):
        def check() -> bool:
            return ops_diagnose._db_cancel_check(runtime, run_id)()
        return check

    def length_retry_factory(max_tokens: int):
        llm = holder.get("llm")
        if llm is None:
            from app.main import app as product_app
            llm = getattr(product_app.state, "llm_ops", product_app.state.llm_no_retry)
        return ops_diagnose.stream_text_executor(llm, max_tokens=max_tokens)

    def length_retry_getter():
        llm = holder.get("llm")
        return None if llm is None else getattr(llm, "last_finish_reason", None)

    return DiagnosisWorker(
        runtime=runtime, candidates_fn=lambda: query_candidates(settings),
        executor_factory=executor_factory, usage_getter=usage_getter,
        model_version=getattr(settings, "llm_model", ""),
        cancel_check_factory=cancel_check_factory,
        max_concurrent=max_concurrent,
        scan_interval=scan_interval,
        stop_timeout=stop_timeout,
        health=_open_health(settings),
        instance_id=runtime.worker_id,
        # L2b：一枚进程内共享闸，覆盖本 worker 所有 run 的每次模型调用
        call_gate=build_call_gate(settings),
        trace_settings=settings,
        checkpointer=checkpointer,
        length_retry_factory=length_retry_factory,
        length_retry_getter=length_retry_getter,
        length_retry_max_output=settings.ops_diag_length_retry_max_output)


def _install_signals(stop: asyncio.Event, loop: asyncio.AbstractEventLoop) -> None:
    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s ⇒ 置停止事件（不再领取，限时等待已领取任务）", signum)
        loop.call_soon_threadsafe(stop.set)

    signal.signal(signal.SIGINT, _on_signal)
    try:
        signal.signal(signal.SIGTERM, _on_signal)
    except (AttributeError, ValueError):
        pass
    if hasattr(signal, "SIGBREAK"):  # Windows：监督者用 CTRL_BREAK 优雅停子进程
        signal.signal(signal.SIGBREAK, _on_signal)


async def _run(settings, *, once: bool, max_concurrent: int, scan_interval: float,
               stop_timeout: float) -> dict:
    from app.main import app as product_app
    from app.main import lifespan as product_lifespan

    async with product_lifespan(product_app):
        from jobs import ops_checkpoint_gc
        async with ops_diagnose.open_checkpointer(settings) as saver:
            try:
                gc_result = await ops_checkpoint_gc.cleanup(settings, saver=saver)
                LOGGER.info("checkpoint GC：%s", gc_result)
            except Exception:  # noqa: BLE001 —— GC 失败不影响诊断主链
                LOGGER.warning("checkpoint GC 失败（worker 继续）", exc_info=True)
            worker = _production_worker(settings, max_concurrent=max_concurrent,
                                        scan_interval=scan_interval, stop_timeout=stop_timeout,
                                        checkpointer=saver)
            if once:
                try:
                    result = await worker.run_once()
                    await worker.drain(timeout=ONCE_DRAIN_TIMEOUT_SECONDS)
                    return result
                finally:
                    if worker._health is not None:
                        worker._health.close()
            loop = asyncio.get_running_loop()
            _install_signals(worker._stop, loop)
            try:
                await worker.run_forever()
                return {"result": "STOPPED"}
            finally:
                if worker._health is not None:
                    worker._health.close()


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_worker",
                                     description="MallOps 常驻诊断消费端（扫描+领取+恢复）")
    parser.add_argument("--once", action="store_true", help="单轮维护：扫描+恢复+至多一个领取，等它跑完")
    parser.add_argument("--max-concurrent", type=int, default=DEFAULT_MAX_CONCURRENT)
    parser.add_argument("--scan-interval", type=float, default=DEFAULT_SCAN_INTERVAL_SECONDS)
    parser.add_argument("--stop-timeout", type=float, default=DEFAULT_STOP_TIMEOUT_SECONDS)
    parser.add_argument("--worker-id", default=None,
                        help="覆盖 mall.ops.worker-id（本地实跑用；仍会加随机后缀）")
    args = parser.parse_args(argv)

    from app.config import load_settings
    settings = load_settings()
    if args.worker_id:
        settings = dataclasses.replace(settings, ops_worker_id=args.worker_id)
    # L1e：常驻 worker 与服务进程同一条集中日志出口（缺省关；CLI 侧经 product_lifespan 已挂）
    from app import log_shipping
    log_shipping.attach_from_settings(settings)
    try:
        result = asyncio.run(_run(settings, once=args.once,
                                  max_concurrent=args.max_concurrent,
                                  scan_interval=args.scan_interval,
                                  stop_timeout=args.stop_timeout))
    except Exception as exc:   # fail-loud：启动自检失败直接非零退出，不吞成"空转"
        LOGGER.error("诊断 worker 启动/运行失败：%s", exc)
        tracing.get_exporter(settings).close()
        return 1
    # 常驻循环结束：把队列里最后一枚根 span 发出去再退出
    tracing.get_exporter(settings).close()
    print(json.dumps(result, ensure_ascii=False, default=str))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
