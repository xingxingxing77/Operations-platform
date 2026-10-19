# -*- coding: utf-8 -*-
"""M12 跨域工作流 —— **落库层**（MO-M12wf-4；表 = MO-M12wf，授权 = MO-M12wf-2）。

只做 run/step 两表的读写，⛔ 不含编排决策（那是 `app.ops_workflow.next_move`）、⛔ 不建计划、⛔ 不调网关。

🔴 **列白名单是硬约束**：`ops_writer` 的授权只有那 14 列（run 7 / step 7，见 `upgrade-ops-user.sql` G-92/G-93）。
本模块每次写都过 `_checked()` —— 传了白名单外的列当场 `ValueError`，**不会**等到 MySQL 回 1143 才发现
（那条错误在 500 字的 error_msg 里很容易被读成"业务失败"）。加列必须**先改授权**再改这里，⛔ 反着来。

🔴 恢复扫描口径（03 §3.11）：`status IN (1,2)`（RUNNING / STEP_VERIFYING）且租约空或已过期 ⇒
`fence + 1` 条件领取；旧持有者的迟到更新因 fence 不匹配而 0 行（与 `ops_repair_execution` 同一套三件套）。
"""

from __future__ import annotations

import datetime as dt
import secrets
from typing import Any, Iterable, Mapping, Sequence

import pymysql

from app import ops_workflow as wf

#: 与 `ops_writer` 的列级 UPDATE 授权逐字一致（G-92 / G-93）
WRITABLE_RUN_COLUMNS = frozenset({
    "status", "current_step", "outcome_code",
    "recovery_owner", "recovery_lease_until", "fence", "finished_at",
})
WRITABLE_STEP_COLUMNS = frozenset({
    "status", "verify_result", "outcome_code", "error_code", "error_msg",
    "started_at", "finished_at",
    # 🔴 MO-M12wf-4b：步行与计划/执行行互链的两个指针列（G-93 已扩；写作时一次定型）
    "plan_id", "execution_id",
})

_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


class StoreError(Exception):
    """落库层拒绝（列越界 / 行不存在 / 条件写 0 行）。"""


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
    """建一个 run + 它的全部步（`PENDING`）。返回 `(run_id, run_no)`。

    steps 缺省取 `ops_workflow.steps_for(scenario)`（冻结清单）；显式传入只用于判据造形。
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
    """读回 run 与步（步按 step_no 升序）。run 不存在 ⇒ StoreError。

    调用方须传 **DictCursor** 连接（`cursorclass=pymysql.cursors.DictCursor`）。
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
    """领取一条可恢复的 run（`status IN (1,2)` 且租约空/过期）⇒ 返回 run_id；抢不到 ⇒ None。

    两步：先挑候选（`FOR UPDATE SKIP LOCKED` 让并发 worker 不互等），再条件写（带原 fence）——
    0 行 = 被别的 worker 抢先，返回 None（⛔ 当失败）。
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
    """把某步从 `from_status` 条件改到 `to_status`；合法边由 `assert_step_transition` 先判。

    返回 True = 改到（1 行）；False = 状态已被别人改走（0 行，⛔ 不算失败，交上层重读决策）。
    列越界 / 非法边 ⇒ `StoreError` / `IllegalTransition`（都发生在发 SQL 之前）。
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
    """收口 run（`DONE`/`BLOCKED`/`CANCELLED`）；非法边当场 raise。"""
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
    """把 run 放回 `RUNNING` 并**释放租约**（本轮推进结束后交回扫描面）。

    ⛔ 不清 fence：fence 只在领取时递增，清掉等于让旧持有者的迟到更新重新变合法。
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
