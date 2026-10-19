# -*- coding: utf-8 -*-
"""MO-M12wf-5 判据：**编排循环**（`app/ops_workflow_runner.py`）。

- **纯逻辑档**（永远跑）：必填参数从**真注册表**现读（S1 要 `apply_id`、S5 要 `order_id`+`expect_status`…）；
  `order_id` 自动补参（run 上就有）。
- **真库档**（`MALL_OPS_TEST_MYSQL` 缺省即 skip）：全链 ——
  建 run → tick ⇒ `CREATED_PLAN`（计划 PLAN_READY、步 WAITING_APPROVAL、plan_id 指针在位）
  → tick ⇒ `WAITED_APPROVAL`（无执行行）→ 人批准并执行（判据里以**直插执行行**模拟，⛔ 编排层不触发）
  → tick ⇒ `STEP_SETTLED`（步 VERIFIED、verify_result 搬运）→ … → `RUN_DONE`。
  另两条：缺参数 ⇒ `PARAMS_MISSING` 且**零写**；动作未启用（S1 退款=通道未验 / S3 积分=禁改分 / S6=L3）
  ⇒ `ACTION_DISABLED` 且**零写**（该步只能 SKIPPED 或转人工，⛔ 编排层代起计划）。

🔴 启用档现读（2026-10-19，`actions.yaml`）：六步里只有 **S2/S4/S5 enabled**；
   S1（execute_approved_refund）/S3（reconcile_member_integration）/S6（close_refund_request）均 false
   ⇒ 真库档按「SKIPPED 绕行」走全链（这就是"降维可用路径"的实证）。
"""

from __future__ import annotations

import os

import pymysql
import pytest

from app import ops_workflow_runner as runner
from app import ops_workflow_store as store
from app import ops_workflow as wf

TEST_URL_ENV = "MALL_OPS_TEST_MYSQL"


# ---------------------------------------------------------------------------
# 纯逻辑档
# ---------------------------------------------------------------------------

def test_required_params_come_from_registry():
    assert runner.required_params("execute_approved_refund") == ["apply_id"]
    assert runner.required_params("close_paid_order") == ["order_id", "expect_status"]
    assert runner.required_params("return_coupon_by_order") == ["order_id"]


def test_missing_params_auto_fills_order_id():
    assert runner.missing_params("close_paid_order", {"expect_status": 1},
                                 auto={"order_id": 99}) == []
    assert runner.missing_params("execute_approved_refund", {},
                                 auto={"order_id": 99}) == ["apply_id"]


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


def _skip(conn, run_id: int, step_no: int) -> None:
    assert store.advance_step(conn, run_id=run_id, step_no=step_no,
                              from_status=wf.STEP_PENDING, to_status=wf.STEP_SKIPPED)


def _plan_count(conn, incident_id: int) -> int:
    with conn.cursor() as cur:
        cur.execute("SELECT COUNT(*) AS n FROM ops_repair_plan WHERE incident_id=%s",
                    (incident_id,))
        return int(cur.fetchone()["n"])


def _insert_execution(conn, plan_id: int, order_id: int, action: str,
                      outcome: str = "RECONCILED", failed: bool = False) -> None:
    """模拟「人批准 + 网关执行」的终态：插执行行 **并把计划一并推到终态**（真实流里是网关做的：
    VERIFIED ⇒ 计划 RESOLVED(7)；FAILED ⇒ 计划 FAILED(8)。漏了这半边，下一步起草会撞
    `uk_ops_plan_active`（一 incident 一活动计划）⇒ PLAN_COLLISION —— 首跑即踩）。"""
    with conn.cursor() as cur:
        cur.execute(
            "INSERT INTO ops_repair_execution (plan_id, plan_version, order_id, action,"
            " params_digest, params_snapshot, preconditions_snapshot, idempotency_key,"
            " precheck_result, status, outcome_code, verify_result, error_msg, finished_at)"
            " VALUES (%s, 1, %s, %s, %s, '{}', '{}', %s, '{}', %s, %s,"
            " '[{\"invariant_id\":\"S\",\"pass\":true}]', %s, NOW())",
            (plan_id, order_id, action, "0" * 64, f"IT-M12WF-5:{plan_id}:{action}:1",
             5 if failed else 4, "REFUND_MISSING" if failed else outcome,
             "IT 模拟失败" if failed else None))
        cur.execute("UPDATE ops_repair_plan SET status=%s WHERE id=%s",
                    (8 if failed else 7, plan_id))


def _cleanup(conn, run_id: int, incident_id: int) -> None:
    with conn.cursor() as cur:
        cur.execute("DELETE FROM ops_repair_execution WHERE plan_id IN"
                    " (SELECT id FROM (SELECT id FROM ops_repair_plan"
                    "  WHERE incident_id=%s) x)", (incident_id,))
        cur.execute("DELETE FROM ops_repair_plan WHERE incident_id=%s", (incident_id,))
        cur.execute("DELETE FROM ops_workflow_step WHERE run_id=%s", (run_id,))
        cur.execute("DELETE FROM ops_workflow_run WHERE id=%s", (run_id,))


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
def test_action_disabled_and_params_missing_are_both_zero_write():
    """S1 未启用（通道未验）⇒ ACTION_DISABLED；S4 缺 sku_id ⇒ PARAMS_MISSING —— 两腿都 ⛔ 零写。"""
    conn = _conn()
    run_id = None
    try:
        run_id, _ = store.create_run(conn, incident_id=990041, order_id=990042,
                                     scenario="cancel_paid_partially_shipped_order")
        out1 = runner.tick(conn, run_id, step_params={})       # S1 execute_approved_refund = false
        assert out1.kind == runner.TICK_ACTION_DISABLED and out1.step_no == 1
        assert _plan_count(conn, 990041) == 0                  # ⛔ 零写
        _skip(conn, run_id, 1)
        _skip(conn, run_id, 2)
        _skip(conn, run_id, 3)
        out2 = runner.tick(conn, run_id, step_params={})       # S4 缺 sku_id
        assert out2.kind == runner.TICK_PARAMS_MISSING and out2.step_no == 4
        assert _plan_count(conn, 990041) == 0                  # ⛔ 零写
    finally:
        if run_id is not None:
            _cleanup(conn, run_id, 990041)
        conn.close()


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
def test_full_loop_s2_s4_s5_reaches_done_with_s1_s3_s6_skipped():
    conn = _conn()
    run_id = None
    try:
        run_id, _ = store.create_run(conn, incident_id=990051, order_id=990052,
                                     scenario="cancel_paid_partially_shipped_order")
        _skip(conn, run_id, 1)                                 # S1 通道未验 ⇒ 本轮绕行

        # S2：order_id 自动补（空 dict）⇒ 建计划；步 WAITING_APPROVAL + plan_id 指针
        out1 = runner.tick(conn, run_id, step_params={})
        assert out1.kind == runner.TICK_CREATED_PLAN and out1.step_no == 2
        plan2 = int(out1.detail.split("=")[1])
        with conn.cursor() as cur:
            cur.execute("SELECT status, plan_id FROM ops_workflow_step"
                        " WHERE run_id=%s AND step_no=2", (run_id,))
            row = cur.fetchone()
        assert row["status"] == wf.STEP_WAITING_APPROVAL and row["plan_id"] == plan2
        with conn.cursor() as cur:
            cur.execute("SELECT status, action, created_by FROM ops_repair_plan WHERE id=%s",
                        (plan2,))
            plan = cur.fetchone()
        assert plan["status"] == 1 and plan["action"] == "return_coupon_by_order"
        assert plan["created_by"].startswith("workflow:WF-")

        # 无执行行 ⇒ 等（⛔ 编排层不触发执行）
        assert runner.tick(conn, run_id, step_params={}).kind == runner.TICK_WAITED_APPROVAL

        # 人执行（直插执行行模拟）⇒ 步 VERIFIED
        _insert_execution(conn, plan2, 990052, "return_coupon_by_order")
        assert runner.tick(conn, run_id, step_params={}).kind == runner.TICK_STEP_SETTLED

        # S3 未启用（禁改分）⇒ ACTION_DISABLED；SKIPPED 绕行
        out2 = runner.tick(conn, run_id, step_params={})
        assert out2.kind == runner.TICK_ACTION_DISABLED and out2.step_no == 3
        _skip(conn, run_id, 3)

        # S4：sku_id 必填
        out3 = runner.tick(conn, run_id, step_params={4: {"sku_id": 990061}})
        assert out3.kind == runner.TICK_CREATED_PLAN and out3.step_no == 4
        plan4 = int(out3.detail.split("=")[1])
        _insert_execution(conn, plan4, 990052, "reconcile_stock_lock_ledger")
        assert runner.tick(conn, run_id, step_params={}).kind == runner.TICK_STEP_SETTLED

        # S5：expect_status 必填（order_id 自动补）
        out4 = runner.tick(conn, run_id, step_params={5: {"expect_status": 1}})
        assert out4.kind == runner.TICK_CREATED_PLAN and out4.step_no == 5
        plan5 = int(out4.detail.split("=")[1])
        _skip(conn, run_id, 6)                                 # S6 = L3 永不自主 ⇒ 绕行
        _insert_execution(conn, plan5, 990052, "close_paid_order")
        # 末步结算 ⇒ 同一 tick 直接 DONE
        out5 = runner.tick(conn, run_id, step_params={})
        assert out5.kind == runner.TICK_RUN_DONE
        with conn.cursor() as cur:
            cur.execute("SELECT status, outcome_code FROM ops_workflow_run WHERE id=%s", (run_id,))
            row = cur.fetchone()
        assert row["status"] == wf.RUN_DONE and row["outcome_code"] == "ALL_STEPS_VERIFIED"
    finally:
        if run_id is not None:
            _cleanup(conn, run_id, 990051)
        conn.close()
