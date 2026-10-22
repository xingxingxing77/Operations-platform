# -*- coding: utf-8 -*-
"""跨域工作流的数据库读写层。

只负责 `ops_workflow_run` / `ops_workflow_step` 两张表的读写，不做任何编排决策
（那是 `app.ops_workflow.next_move` 的职责），不创建计划，也不调用网关。

列白名单是硬约束：数据库用户 `ops_writer` 只被授予这 14 列的 UPDATE 权限
（run 表 7 列 / step 表 7 列，见 `upgrade-ops-user.sql`）。本模块每次写都经过
`_checked()` 过滤：传入白名单之外的列会当场抛 StoreError，而不是等 MySQL 报 1143
权限错误——那条错误夹在长 error_msg 里很容易被误读成业务失败。要给某列增加写权限，
必须先扩数据库授权、再改这里的白名单，顺序不能反。

恢复扫描：`status IN (1,2)`（RUNNING / STEP_VERIFYING）且租约为空或已过期的行，
用带 `fence + 1` 的条件更新来领取；fence 变过之后，旧持有者的迟到更新只会命中 0 行
（与 `ops_repair_execution` 使用同一套租约 + fence 机制）。
"""

from __future__ import annotations

import datetime as dt
import secrets
from typing import Any, Iterable, Mapping, Sequence

import pymysql

from app import ops_workflow as wf

#: run 表允许写的列，必须与 `ops_writer` 数据库用户的列级 UPDATE 授权保持一致
WRITABLE_RUN_COLUMNS = frozenset({
    "status", "current_step", "outcome_code",
    "recovery_owner", "recovery_lease_until", "fence", "finished_at",
})
WRITABLE_STEP_COLUMNS = frozenset({
    "status", "verify_result", "outcome_code", "error_code", "error_msg",
    "started_at", "finished_at",
    # 步骤与修复计划/执行记录互链的两个指针列（数据库授权已包含这两列）
    "plan_id", "execution_id",
})

_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


class StoreError(Exception):
    """存储层拒绝写入或读取：列不在授权白名单内、行不存在、条件更新命中 0 行。"""


def _checked(fields: Mapping[str, Any], allowed: frozenset[str]) -> dict[str, Any]:
    bad = sorted(set(fields) - allowed)
    if bad:
        raise StoreError(f"写列不在授权白名单内：{bad}（白名单={sorted(allowed)}；要加列先改 upgrade-ops-user.sql）")
    return dict(fields)


def _set_clause(fields: Mapping[str, Any]) -> tuple[str, list[Any]]:
    parts = [f"`{k}` = %s" for k in fields]
    return ", ".join(parts), list(fields.values())


# ---------------------------------------------------------------------------
# 建 / 读
# ---------------------------------------------------------------------------

def create_run(conn: pymysql.connections.Connection, *, incident_id: int, order_id: int,
               scenario: str, steps: Sequence[wf.StepSpec] | None = None,
               run_no: str | None = None) -> tuple[int, str]:
    """插入一个 run 及其全部步骤（初始状态 `PENDING`），返回 `(run_id, run_no)`。

    steps 缺省时取 `ops_workflow.steps_for(scenario)` 的场景固定步骤清单；
    显式传入 steps 只用于测试中构造特定步骤形状。
    """
    spec = tuple(steps) if steps is not None else wf.steps_for(scenario)
    no = run_no or wf.new_run_no()
    with conn.cursor() as cur:
        cur.execute(
            "INSERT INTO ops_workflow_run (run_no, incident_id, order_id, scenario, status,"
            " current_step, total_steps) VALUES (%s, %s, %s, %s, %s, 0, %s)",
            (no, incident_id, order_id, scenario, wf.RUN_RUNNING, len(spec)))
        run_id = int(cur.lastrowid)
        cur.executemany(
            "INSERT INTO ops_workflow_step (run_id, step_no, action_id, idempotency_key, status)"
            " VALUES (%s, %s, %s, %s, %s)",
            [(run_id, s.step_no, s.action_id,
              wf.step_idempotency_key(no, s.step_no, s.scope), wf.STEP_PENDING) for s in spec])
    return run_id, no


def load(conn: pymysql.connections.Connection, run_id: int) -> tuple[wf.RunView, tuple[wf.StepView, ...]]:
    """读回 run 与其步骤（按 step_no 升序）；run 不存在时抛 StoreError。

    连接必须是 DictCursor（`cursorclass=pymysql.cursors.DictCursor`），否则按列名取值会失败。
    """
    with conn.cursor() as cur:
        cur.execute("SELECT id, run_no, status, current_step, scenario, incident_id, order_id"
                    " FROM ops_workflow_run WHERE id = %s", (run_id,))
        row = cur.fetchone()
        if row is None:
            raise StoreError(f"run 不存在：{run_id}")
        cur.execute("SELECT step_no, status, action_id, plan_id FROM ops_workflow_step"
                    " WHERE run_id = %s ORDER BY step_no", (run_id,))
        steps = tuple(wf.StepView(step_no=int(r["step_no"]), status=int(r["status"]),
                                  action_id=r["action_id"],
                                  plan_id=(int(r["plan_id"]) if r["plan_id"] is not None else None))
                      for r in cur.fetchall())
    return wf.RunView(run_id=int(row["id"]), run_no=row["run_no"], status=int(row["status"]),
                      current_step=int(row["current_step"]), scenario=row["scenario"],
                      incident_id=int(row["incident_id"]),
                      order_id=int(row["order_id"])), steps


# ---------------------------------------------------------------------------
# 恢复扫描（租约 + fence）
# ---------------------------------------------------------------------------

def claim_for_recovery(conn: pymysql.connections.Connection, *, worker: str,
                       lease_seconds: int, run_id: int | None = None) -> int | None:
    """领取一条可恢复的 run（`status IN (1,2)` 且租约为空或已过期），成功返回 run_id，抢不到返回 None。

    分两步：先挑候选行（`FOR UPDATE SKIP LOCKED`，并发 worker 之间互不等待），
    再带原 fence 做条件更新——更新 0 行说明被别的 worker 抢先，返回 None，这是正常的竞争结果而不是失败。
    """
    pick_sql = (
        "SELECT id, fence FROM ops_workflow_run"
        " WHERE status IN (%s, %s) AND (recovery_lease_until IS NULL OR recovery_lease_until < NOW())"
        + (" AND id = %s" if run_id is not None else "")
        + " ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED")
    params: list[Any] = [wf.RUN_RUNNING, wf.RUN_STEP_VERIFYING]
    if run_id is not None:
        params.append(run_id)
    with conn.cursor() as cur:
        cur.execute(pick_sql, tuple(params))
        row = cur.fetchone()
        if row is None:
            return None
        cur.execute(
            "UPDATE ops_workflow_run"
            " SET recovery_owner = %s, recovery_lease_until = DATE_ADD(NOW(), INTERVAL %s SECOND),"
            "     fence = fence + 1"
            " WHERE id = %s AND fence = %s AND status IN (%s, %s)",
            (worker, lease_seconds, int(row["id"]), int(row["fence"]),
             wf.RUN_RUNNING, wf.RUN_STEP_VERIFYING))
        return int(row["id"]) if cur.rowcount == 1 else None


# ---------------------------------------------------------------------------
# 步 / run 的条件写（先过状态机，再过列白名单）
# ---------------------------------------------------------------------------

def advance_step(conn: pymysql.connections.Connection, *, run_id: int, step_no: int,
                 from_status: int, to_status: int, **fields: Any) -> bool:
    """把某个步骤从 `from_status` 条件更新为 `to_status`；合法的状态迁移先由 `assert_step_transition` 校验。

    返回 True 表示更新成功（1 行）；返回 False 表示状态已被其他执行者改走（0 行）——
    这不是失败，调用方应重读当前状态再决定下一步。
    列不在白名单或状态边非法时抛 StoreError / IllegalTransition，都发生在发出 SQL 之前。
    """
    body = _checked(fields, WRITABLE_STEP_COLUMNS)
    wf.assert_step_transition(from_status, to_status)
    body["status"] = to_status
    set_sql, vals = _set_clause(body)
    with conn.cursor() as cur:
        cur.execute(
            f"UPDATE ops_workflow_step SET {set_sql}"
            " WHERE run_id = %s AND step_no = %s AND status = %s",
            (*vals, run_id, step_no, from_status))
        return cur.rowcount == 1


def settle_run(conn: pymysql.connections.Connection, *, run_id: int, from_status: int,
               to_status: int, outcome_code: str | None = None) -> bool:
    """把 run 收敛到终态（`DONE`/`BLOCKED`/`CANCELLED`）；非法的状态迁移当场抛异常。"""
    wf.assert_run_transition(from_status, to_status)
    body = _checked({"status": to_status, "outcome_code": outcome_code,
                     "finished_at": dt.datetime.now()}, WRITABLE_RUN_COLUMNS)
    set_sql, vals = _set_clause(body)
    with conn.cursor() as cur:
        cur.execute(
            f"UPDATE ops_workflow_run SET {set_sql} WHERE id = %s AND status = %s",
            (*vals, run_id, from_status))
        return cur.rowcount == 1


def park_run(conn: pymysql.connections.Connection, *, run_id: int, from_status: int) -> None:
    """把 run 状态放回 `RUNNING` 并释放租约，交还给恢复扫描面。

    注意不清空 fence：fence 只在领取时递增，清掉它会让旧持有者的迟到更新重新变成合法写入。
    """
    if from_status == wf.RUN_STEP_VERIFYING:
        wf.assert_run_transition(from_status, wf.RUN_RUNNING)
    elif from_status != wf.RUN_RUNNING:
        raise StoreError(f"park_run 只接受 RUNNING/STEP_VERIFYING（实际 {from_status}）")
    body = _checked({"status": wf.RUN_RUNNING, "recovery_owner": None,
                     "recovery_lease_until": None}, WRITABLE_RUN_COLUMNS)
    set_sql, vals = _set_clause(body)
    with conn.cursor() as cur:
        cur.execute(
            f"UPDATE ops_workflow_run SET {set_sql} WHERE id = %s AND status = %s",
            (*vals, run_id, from_status))
