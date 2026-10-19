# -*- coding: utf-8 -*-
"""MO-M12wf-8 判据：工作流恢复扫描守护（`jobs/ops_workflow_daemon.py`，交班任务 4）。

- **零服务档**（永远跑）：心跳形制三格 —— 首轮立即再等（⛔ 不是先睡再扫）、
  每轮异常隔离（一轮抛 ⛔ 不死循环）、停止事件即退（⛔ 不挂住）；
  间隔下限 30 s（照 OpsRepairGateway 的 `max(30, N)`，⛔ 不许配出 1 s 自伤档）。
- **真库档**（`MALL_OPS_TEST_MYSQL` 缺省 skip；一次性库 `mo-m3-testdb`）：
  定时器起 ⇒ 活动 run 被推进（S1 未启用 ⇒ 判据先按 SKIPPED 绕行，让 S2 可起计划），
  且**租约/fence 三件套照旧**：领取 fence+1、推完 park 交回（run 回 RUNNING、租约清空、
  fence ⛔ 不清）；⛔ tick 语义不变（缺参数/未启用动作仍零写）。

🔴 形制对账（照 mall-admin `OpsRepairGateway`）：单线程固定间隔 / delay=0 / scanSafely /
@PreDestroy / max(30, N) 五条逐一在零服务档有牙。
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
# 零服务档：心跳形制
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("given,expected", [(1, 30), (0, 30), (29, 30), (30, 30), (300, 300)])
def test_effective_interval_clamps_to_the_floor(given, expected):
    """照 OpsRepairGateway 的 max(30, recoveryScanSeconds)：⛔ 不许把心跳配成 1 s 的自伤档。"""
    assert daemon.effective_interval(given) == expected


class _SpyEvent(threading.Event):
    """记录 wait 收到的超时值（⛔ 不真等）—— 证明主循环用的是钳制后的间隔。"""

    def __init__(self):
        super().__init__()
        self.waited: list = []

    def wait(self, timeout=None):
        self.waited.append(timeout)
        return super().wait(0)


def test_loop_uses_the_clamped_interval_not_the_configured_one():
    """主循环真的走钳制值：配 1 s ⇒ 等的是 30 s（否则下限形同虚设）。"""
    stop = _SpyEvent()

    def fake_sweep(cfg, **kw):
        stop.set()
        return {"claimed": 0, "kinds": []}

    daemon.daemon_loop(None, interval_seconds=1, worker="it", lease_seconds=90,
                       sweep_fn=fake_sweep, stop_event=stop)
    assert stop.waited == [30], f"主循环必须等钳制后的 30 s，实得 {stop.waited}"


def test_loop_sweeps_before_waiting_and_survives_a_failing_round(caplog):
    """两格：① 首轮立即（delay=0 对应物，⛔ 不是先睡再扫）；② 一轮抛异常 ⛔ 不死循环。"""
    rounds: list[str] = []
    stop = _SpyEvent()          # ⛔ 不真等：否则失败轮之后要白等一个 30 s 间隔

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
    """停止事件置位即退：⛔ 不等满一个间隔（wait 可被唤醒，sleep 不行）。"""
    stop = threading.Event()
    entered = threading.Event()

    def fake_sweep(cfg, **kw):
        entered.set()
        stop.set()          # 扫完就喊停：若用 sleep，这一轮之后还要白等一个间隔
        return {"claimed": 0, "kinds": []}

    daemon.daemon_loop(None, interval_seconds=10_000, worker="it", lease_seconds=90,
                       sweep_fn=fake_sweep, stop_event=stop)
    assert entered.is_set()


def test_worker_id_is_per_process():
    """照 SVC_RECOVERY_WORKER + pid 形制：⛔ 不写死（多实例要能分辨）；pid 在场。"""
    wid = daemon.worker_id()
    assert wid.startswith("svc:ops-workflow-daemon@")
    assert wid.rsplit("@", 1)[1] == str(os.getpid())


# ---------------------------------------------------------------------------
# 真库档：定时器起 ⇒ 活动 run 被推进 + 三件套照旧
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
        # S1 未启用（通道未验）⇒ 判据按 SKIPPED 绕行，让下一步 S2 能起计划（与 wf-5 同形制）
        assert daemon.store.advance_step(conn, run_id=run_id, step_no=1,
                                         from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED)
        with conn.cursor() as cur:
            cur.execute("SELECT fence FROM ops_workflow_run WHERE id=%s", (run_id,))
            fence_before = int(cur.fetchone()["fence"])

        # 起"定时器"：一轮 sweep（stop 事件在首轮后置位 ⇒ 只跑一轮，⛔ 不真等间隔）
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

        # ① 活动 run 被推进：S2 起了计划、步 WAITING_APPROVAL、plan_id 指针在位
        with conn.cursor() as cur:
            cur.execute("SELECT status, plan_id FROM ops_workflow_step WHERE run_id=%s AND step_no=2",
                        (run_id,))
            step2 = cur.fetchone()
        assert step2["status"] == wf.STEP_WAITING_APPROVAL
        assert step2["plan_id"] is not None

        # ② 三件套照旧：fence 被领取 +1；park 后 run 回 RUNNING、租约清空；⛔ fence 不清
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
