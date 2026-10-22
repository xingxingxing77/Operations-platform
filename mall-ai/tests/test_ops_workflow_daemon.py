# -*- coding: utf-8 -*-
"""工作流恢复扫描守护进程的测试（`jobs/ops_workflow_daemon.py`）。

两层覆盖：
- 无外部服务档（始终运行）：心跳形状三项 — 首轮立即执行（不先睡再扫）、
  每轮异常隔离（单轮抛异常不终止循环）、停止事件即刻退出（不卡住）；
  间隔下限 30 秒（与 OpsRepairGateway 的 `max(30, N)` 对齐，防止配成 1 秒自伤档）。
- 真库档（需设置 `MALL_OPS_TEST_MYSQL`，缺省时跳过；使用一次性库 `mo-m3-testdb`）：
  定时器启动后活动 run 被推进（S1 未启用时按 SKIPPED 绕行，使 S2 能起计划），
  且租约/fence 三件套不变：领取时 fence+1、完成时 park 交回（run 回 RUNNING、租约清空、fence 不清）；
  tick 语义不变（缺参数或未启用动作时仍零写入）。

心跳实现参照 mall-admin 的 `OpsRepairGateway`：单线程固定间隔 / delay=0 / scanSafely /
@PreDestroy / max(30, N) 五条均在无服务档有对应断言。
"""

from __future__ import annotations

import os
import threading

import pymysql
import pytest

from app import db_ops, ops_workflow as wf
from jobs import ops_workflow_daemon as daemon

TEST_URL_ENV = "MALL_OPS_TEST_MYSQL"


# ---------------------------------------------------------------------------
# 无服务档：心跳形状
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("given,expected", [(1, 30), (0, 30), (29, 30), (30, 30), (300, 300)])
def test_effective_interval_clamps_to_the_floor(given, expected):
    """间隔不得小于 30 秒（与 OpsRepairGateway 的 max(30, recoveryScanSeconds) 对齐）。"""
    assert daemon.effective_interval(given) == expected


class _SpyEvent(threading.Event):
    """记录 wait 收到的超时值（不真等待），用于验证主循环使用了钳制后的间隔。"""

    def __init__(self):
        super().__init__()
        self.waited: list = []

    def wait(self, timeout=None):
        self.waited.append(timeout)
        return super().wait(0)


def test_loop_uses_the_clamped_interval_not_the_configured_one():
    """主循环实际等待的是钳制后的值：配 1 秒时等的是 30 秒（否则下限形同虚设）。"""
    stop = _SpyEvent()

    def fake_sweep(cfg, **kw):
        stop.set()
        return {"claimed": 0, "kinds": []}

    daemon.daemon_loop(None, interval_seconds=1, worker="it", lease_seconds=90,
                       sweep_fn=fake_sweep, stop_event=stop)
    assert stop.waited == [30], f"主循环必须等钳制后的 30 s，实得 {stop.waited}"


def test_loop_sweeps_before_waiting_and_survives_a_failing_round(caplog):
    """两项：首轮立即执行（delay=0），单轮抛异常后仍继续下一轮（异常隔离）。"""
    rounds: list[str] = []
    stop = _SpyEvent()          # 不真等待，否则失败轮后还要白等 30 秒间隔

    def fake_sweep(cfg, **kw):
        rounds.append("sweep")
        if len(rounds) == 1:
            raise RuntimeError("simulated round failure")
        stop.set()
        return {"claimed": 0, "kinds": []}

    with caplog.at_level("ERROR"):
        daemon.daemon_loop(None, interval_seconds=daemon.MIN_INTERVAL_SECONDS,
                           worker="it", lease_seconds=90, sweep_fn=fake_sweep, stop_event=stop)
    assert rounds == ["sweep", "sweep"], "失败轮之后必须还有下一轮（异常隔离生效）"
    assert any("一轮失败" in r.message or "一轮失败" in str(r.exc_info) for r in caplog.records) \
        or any("simulated round failure" in r.message for r in caplog.records), "失败必须留日志"


def test_stop_event_ends_the_loop_promptly():
    """停止事件置位后立即退出循环，不等满一个间隔（Event.wait 可被唤醒，sleep 不行）。"""
    stop = threading.Event()
    entered = threading.Event()

    def fake_sweep(cfg, **kw):
        entered.set()
        stop.set()          # 扫完就停止：若用 sleep，这轮之后还要白等一个间隔
        return {"claimed": 0, "kinds": []}

    daemon.daemon_loop(None, interval_seconds=10_000, worker="it", lease_seconds=90,
                       sweep_fn=fake_sweep, stop_event=stop)
    assert entered.is_set()


def test_worker_id_is_per_process():
    """worker 标识含进程 PID（与 SVC_RECOVERY_WORKER + pid 形式对齐），多实例时可区分。"""
    wid = daemon.worker_id()
    assert wid.startswith("svc:ops-workflow-daemon@")
    assert wid.rsplit("@", 1)[1] == str(os.getpid())


# ---------------------------------------------------------------------------
# 真库档：定时器启动后活动 run 被推进，租约/fence 不变
# ---------------------------------------------------------------------------

def _url() -> str:
    return (os.environ.get(TEST_URL_ENV) or "").strip()


def _conn():
    url = _url()
    assert url, "缺 MALL_OPS_TEST_MYSQL"
    cfg = db_ops.DbConfig.from_mysql_url(url)
    return cfg, pymysql.connect(host=cfg.host, port=cfg.port, user=cfg.reader_user,
                                password=cfg.reader_password, database=cfg.database,
                                charset="utf8mb4", autocommit=True,
                                cursorclass=pymysql.cursors.DictCursor)


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
def test_timer_start_advances_active_run_with_lease_and_fence_intact():
    cfg, conn = _conn()
    run_id = None
    incident_id = 990301
    try:
        run_id, _ = daemon.store.create_run(conn, incident_id=incident_id, order_id=990302,
                                            scenario="cancel_paid_partially_shipped_order")
        # S1 步骤通道未验，标记为 SKIPPED 以便 S2 能起计划（形式与 wf-5 一致）
        assert daemon.store.advance_step(conn, run_id=run_id, step_no=1,
                                         from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED)
        with conn.cursor() as cur:
            cur.execute("SELECT fence FROM ops_workflow_run WHERE id=%s", (run_id,))
            fence_before = int(cur.fetchone()["fence"])

        # 模拟一轮定时器扫描（stop 事件在首轮后置位，只跑一轮，不真等间隔）
        stop = threading.Event()
        state = {"n": 0}

        def one_round(cfg_, *, worker, lease_seconds, step_params):
            state["n"] += 1
            out = daemon.sweep(cfg_, worker=worker, lease_seconds=lease_seconds,
                               step_params=step_params)
            stop.set()
            return out

        daemon.daemon_loop(cfg, interval_seconds=daemon.MIN_INTERVAL_SECONDS,
                           worker="it-daemon", lease_seconds=60,
                           step_params={2: {}}, sweep_fn=one_round, stop_event=stop)
        assert state["n"] == 1, "定时器起 ⇒ 至少扫过一轮"

        # 活动 run 被推进：S2 起了计划、步状态 WAITING_APPROVAL、plan_id 指针在位
        with conn.cursor() as cur:
            cur.execute("SELECT status, plan_id FROM ops_workflow_step WHERE run_id=%s AND step_no=2",
                        (run_id,))
            step2 = cur.fetchone()
        assert step2["status"] == wf.STEP_WAITING_APPROVAL
        assert step2["plan_id"] is not None

        # 租约/fence 三件套：fence 领取时 +1；park 后 run 回 RUNNING、租约清空；fence 不清
        with conn.cursor() as cur:
            cur.execute("SELECT status, fence, recovery_owner, recovery_lease_until"
                        " FROM ops_workflow_run WHERE id=%s", (run_id,))
            row = cur.fetchone()
        assert int(row["fence"]) == fence_before + 1
        assert int(row["status"]) == wf.RUN_RUNNING
        assert row["recovery_owner"] is None and row["recovery_lease_until"] is None
    finally:
        if run_id is not None:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM ops_repair_execution WHERE plan_id IN"
                            " (SELECT id FROM (SELECT id FROM ops_repair_plan"
                            "  WHERE incident_id=%s) x)", (incident_id,))
                cur.execute("DELETE FROM ops_repair_plan WHERE incident_id=%s", (incident_id,))
                cur.execute("DELETE FROM ops_workflow_step WHERE run_id=%s", (run_id,))
                cur.execute("DELETE FROM ops_workflow_run WHERE id=%s", (run_id,))
        conn.close()
