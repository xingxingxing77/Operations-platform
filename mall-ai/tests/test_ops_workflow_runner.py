# -*- coding: utf-8 -*-
"""工作流编排循环（`app/ops_workflow_runner.py`）的测试。

- 纯逻辑档（永远跑）：必填参数从真实注册表现读（S1 要 `apply_id`，S5 要 `order_id`+`expect_status` 等）；
  `order_id` 自动补参（run 上就有这个值）。
- 真库档（未设 `MALL_OPS_TEST_MYSQL` 时 skip）：全链——
  建 run → tick ⇒ `CREATED_PLAN`（计划 PLAN_READY、步 WAITING_APPROVAL、plan_id 指针写入）
  → tick ⇒ `WAITED_APPROVAL`（无执行行）→ 人批准并执行（测试里以直插执行行模拟，编排层自己不触发执行）
  → tick ⇒ `STEP_SETTLED`（步 VERIFIED、verify_result 搬运）→ … → `RUN_DONE`。
  另两条：缺参数 ⇒ `PARAMS_MISSING` 且不写任何数据；动作未启用 ⇒ `ACTION_DISABLED` 且不写任何数据
  （该步只能 SKIPPED 或转人工处理，编排层不代为起草计划）。

当前注册表的启用状态（见 `actions.yaml`）：六步里 S1（execute_approved_refund，2026-10-28 MO-R9
按用户口径「功能正常即验收」翻档）/S2/S4/S5 启用；S3（reconcile_member_integration）/S6（close_refund_request）
未启用 ⇒ 真库档的未启用降级路径改用 S3 验证，全链档对已启用步仍可显式 SKIPPED 绕行（绕行路径本身也是判据）。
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
    """模拟「人批准 + 网关执行」的最终状态：插入执行行并把计划一并推到终态。
    真实流程里推终态这一步由网关完成：执行 VERIFIED ⇒ 计划 RESOLVED(7)；FAILED ⇒ 计划 FAILED(8)。
    漏了这半边，下一步起草会因唯一键 `uk_ops_plan_active`（一个 incident 只允许一个活动计划）
    冲突而得到 PLAN_COLLISION。"""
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
    """S3 未启用（L3 禁令保留，永不自主执行）⇒ ACTION_DISABLED；S4 缺 sku_id ⇒ PARAMS_MISSING——两种情况都不许写库。

    沿革：未启用负样本原用 S1（execute_approved_refund），2026-10-28（MO-R9）它按用户口径翻 enabled
    后改用 S3；判据意图（未启用步零写库）不变。
    """
    conn = _conn()
    run_id = None
    try:
        run_id, _ = store.create_run(conn, incident_id=990041, order_id=990042,
                                     scenario="cancel_paid_partially_shipped_order")
        # S1/S2 已启用 ⇒ 本轮显式绕行（绕行路径本身也是判据）
        _skip(conn, run_id, 1)
        _skip(conn, run_id, 2)
        out1 = runner.tick(conn, run_id, step_params={})       # S3 reconcile_member_integration = false
        assert out1.kind == runner.TICK_ACTION_DISABLED and out1.step_no == 3
        assert _plan_count(conn, 990041) == 0                  # 未写任何计划
        _skip(conn, run_id, 3)
        out2 = runner.tick(conn, run_id, step_params={})       # S4 缺 sku_id
        assert out2.kind == runner.TICK_PARAMS_MISSING and out2.step_no == 4
        assert _plan_count(conn, 990041) == 0                  # 未写任何计划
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
        _skip(conn, run_id, 1)                                 # S1 已翻 enabled（MO-R9，2026-10-28）⇒ 本轮仍显式绕行走 S2 起草路径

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

        # 计划没有对应执行行 ⇒ 继续等待；编排层不触发执行
        assert runner.tick(conn, run_id, step_params={}).kind == runner.TICK_WAITED_APPROVAL

        # 人执行（直插执行行模拟）⇒ 步 VERIFIED
        _insert_execution(conn, plan2, 990052, "return_coupon_by_order")
        assert runner.tick(conn, run_id, step_params={}).kind == runner.TICK_STEP_SETTLED

        # S3 未启用 ⇒ ACTION_DISABLED；SKIPPED 绕行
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
        _skip(conn, run_id, 6)                                 # S6 风险等级为 L3，永不自动执行 ⇒ 绕行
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
