# -*- coding: utf-8 -*-
"""MO-M12wf-4 判据：工作流**落库层**（`app/ops_workflow_store.py`）。

两档（形制照 `test_ops_detect.py`）：
- **纯逻辑档**（永远跑）：列白名单（传白名单外的列 ⇒ `StoreError`，⛔ 等 MySQL 1143）+ 非法迁移发生在发 SQL 之前；
- **真库档**（`MALL_OPS_TEST_MYSQL` 缺省即 skip）：建 run/step → 读回 → 恢复扫描两抢（fence 递增、租约未过期抢不到）→
  条件写（对的 from 改到、错的 from 0 行）→ 收口。**安全联锁拒绝指向 `mall` 库**。
  临时库 = `bash .qoder-tmp/m3/ops_testdb.sh up`（灌 mall.sql + upgrade-ops-tables.sql，含工作流两表）。
"""

from __future__ import annotations

import os

import pymysql
import pytest

from app import ops_workflow as wf
from app import ops_workflow_store as store

TEST_URL_ENV = "MALL_OPS_TEST_MYSQL"


# ---------------------------------------------------------------------------
# 纯逻辑档
# ---------------------------------------------------------------------------

def test_writable_columns_match_granted_columns():
    """白名单 = `upgrade-ops-user.sql` G-92/G-93 授予的那 14 列（run 7 / step 7）。"""
    assert store.WRITABLE_RUN_COLUMNS == {
        "status", "current_step", "outcome_code", "recovery_owner",
        "recovery_lease_until", "fence", "finished_at"}
    assert store.WRITABLE_STEP_COLUMNS == {
        "status", "verify_result", "outcome_code", "error_code", "error_msg",
        "started_at", "finished_at",
        # MO-M12wf-4b：步行与计划/执行行互链的两个指针列
        "plan_id", "execution_id"}


def test_out_of_whitelist_column_is_rejected_before_sql():
    with pytest.raises(store.StoreError, match="授权白名单"):
        store._checked({"run_no": "WF-X"}, store.WRITABLE_RUN_COLUMNS)
    with pytest.raises(store.StoreError, match="授权白名单"):
        store._checked({"action_id": "x"}, store.WRITABLE_STEP_COLUMNS)


def test_illegal_transition_raises_before_any_sql():
    # ⛔ 不需要真库：非法边在发 SQL 之前就抛，传 None 连接也能验
    with pytest.raises(wf.IllegalTransition):
        store.advance_step(None, run_id=1, step_no=1,
                           from_status=wf.STEP_VERIFIED, to_status=wf.STEP_RUNNING)
    with pytest.raises(wf.IllegalTransition):
        store.settle_run(None, run_id=1, from_status=wf.RUN_DONE, to_status=wf.RUN_RUNNING)


def test_park_run_rejects_terminal_from_status():
    with pytest.raises(store.StoreError):
        store.park_run(None, run_id=1, from_status=wf.RUN_DONE)


# ---------------------------------------------------------------------------
# 真库档
# ---------------------------------------------------------------------------

def _url() -> str:
    return (os.environ.get(TEST_URL_ENV) or "").strip()


def _conn():
    url = _url()
    assert url, "缺 MALL_OPS_TEST_MYSQL"
    parts = url.split("://", 1)[1]
    creds, hostpart = parts.split("@", 1)
    user, pwd = creds.split(":", 1)
    hostport, db = hostpart.split("/", 1)
    host, port = hostport.split(":", 1)
    assert db != "mall", "⛔ 拒绝指向 mall 现库（评测事实源）"
    return pymysql.connect(host=host, port=int(port), user=user, password=pwd, database=db,
                           charset="utf8mb4", autocommit=True,
                           cursorclass=pymysql.cursors.DictCursor)


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
def test_create_load_claim_and_advance_roundtrip():
    conn = _conn()
    run_id = step_id = None
    try:
        # 1) 建：run + 六步全 PENDING，幂等键形制对
        run_id, run_no = store.create_run(conn, incident_id=990001, order_id=990002,
                                          scenario="cancel_paid_partially_shipped_order")
        view, steps = store.load(conn, run_id)
        assert view.status == wf.RUN_RUNNING and view.run_no == run_no
        assert [s.step_no for s in steps] == [1, 2, 3, 4, 5, 6]
        assert all(s.status == wf.STEP_PENDING for s in steps)
        with conn.cursor() as cur:
            cur.execute("SELECT idempotency_key FROM ops_workflow_step WHERE run_id=%s AND step_no=5",
                        (run_id,))
            key = cur.fetchone()["idempotency_key"]
        assert key == f"{run_no}:5:order:{{order_id}}:close"

        # 2) 恢复扫描两抢：第一次抢到 fence=1；租约未过期 ⇒ 第二次抢不到
        assert store.claim_for_recovery(conn, worker="it-worker-A", lease_seconds=60,
                                        run_id=run_id) == run_id
        with conn.cursor() as cur:
            cur.execute("SELECT fence, recovery_owner FROM ops_workflow_run WHERE id=%s", (run_id,))
            row = cur.fetchone()
        assert row["fence"] == 1 and row["recovery_owner"] == "it-worker-A"
        assert store.claim_for_recovery(conn, worker="it-worker-B", lease_seconds=60,
                                        run_id=run_id) is None
        # 租约人为过期 ⇒ B 抢到，fence=2（A 的迟到写会被 fence 条件挡掉）
        with conn.cursor() as cur:
            cur.execute("UPDATE ops_workflow_run SET recovery_lease_until = NOW() - INTERVAL 1 SECOND"
                        " WHERE id=%s", (run_id,))
        assert store.claim_for_recovery(conn, worker="it-worker-B", lease_seconds=60,
                                        run_id=run_id) == run_id
        with conn.cursor() as cur:
            cur.execute("SELECT fence, recovery_owner FROM ops_workflow_run WHERE id=%s", (run_id,))
            assert cur.fetchone() == {"fence": 2, "recovery_owner": "it-worker-B"}

        # 3) 步条件写：对的 from 改到；错的 from 0 行（⛔ 当失败）
        assert store.advance_step(conn, run_id=run_id, step_no=1,
                                  from_status=wf.STEP_PENDING, to_status=wf.STEP_RUNNING,
                                  started_at=None) is True
        assert store.advance_step(conn, run_id=run_id, step_no=1,
                                  from_status=wf.STEP_PENDING, to_status=wf.STEP_RUNNING) is False
        assert store.advance_step(conn, run_id=run_id, step_no=1,
                                  from_status=wf.STEP_RUNNING, to_status=wf.STEP_VERIFIED,
                                  verify_result='[{"invariant_id":"S1","pass":true}]',
                                  outcome_code="REFUND_VERIFIED") is True
        _, steps = store.load(conn, run_id)
        assert steps[0].status == wf.STEP_VERIFIED

        # 4) 收口：先 PARKING 回 RUNNING 再 DONE
        store.park_run(conn, run_id=run_id, from_status=wf.RUN_RUNNING)
        assert store.settle_run(conn, run_id=run_id, from_status=wf.RUN_RUNNING,
                                to_status=wf.RUN_DONE, outcome_code="ALL_STEPS_VERIFIED") is True
        view, _ = store.load(conn, run_id)
        assert view.status == wf.RUN_DONE
    finally:
        # 删净：步骤先删（逻辑外键，无 FK 但顺序照旧）
        with conn.cursor() as cur:
            if run_id is not None:
                cur.execute("DELETE FROM ops_workflow_step WHERE run_id=%s", (run_id,))
                cur.execute("DELETE FROM ops_workflow_run WHERE id=%s", (run_id,))
        conn.close()
