# -*- coding: utf-8 -*-
"""MO-M7j 判据：诊断收尾起草 `ops_repair_plan`（7f-A · 走 (乙) mall-ai 起草）。

缺口形状（MO-M7f §3 缺口 A / MO-M7i 侦察结论）：端到端「诊断 → 批准」之间**没有计划起草件**
——`INSERT INTO ops_repair_plan` 生产码零命中，链路第 4 步一直由 e2e 工装代填。
权限面已把这件事**唯一地**派给 mall-ai（`upgrade-ops-user.sql` 的 **R-29/R-30** 撤了
`ops_writer_admin` 的 plan INSERT、**G-29** 把 9 列列级 INSERT 授给 `ops_writer`）⇒ 本节测的就是那条路。

两档设计（照 `test_ops_detect.py` 形制）：

- **纯逻辑档**（永远跑）：SQL 模板列清单 = G-29 的 9 列（⛔ 不含 `status`/资格位/审批三列）、
  动作必须来自注册表（未注册/未启用 ⇒ 不落库）、注册表字段（`risk_level`/`preconditions`）确实被带出来、
  事件 `repair_plan_created` 在起草成功后落。
- **真库档**（`MALL_OPS_TEST_MYSQL` 缺省即 skip）：`status` 由 DDL 默认落 `PLAN_READY(1)`、
  审批四列全 NULL、资格位 0、`plan_active` 生成列 = incident_id、**终态后可再起草 ⇒ 版号递增**、
  **已有活动计划 ⇒ 拒绝起草（一 incident 一活动计划）**、非法动作一行都不落。

🔴 真库档只认 `MALL_OPS_TEST_MYSQL`（`mysql://user:pw@host:port/db`），安全联锁拒绝指向
  本机评测事实源（`cm-mysql` 3307/mall，与 MO-M5d2 同一条）。判据容器已现成：
  `bash .qoder-tmp/m5d2/ops_procdb.sh up`（库名 `mall`，整份 `upgrade-ops-user.sql` 落库）。

批级变异（不落进本文件，收口时脚本执行 + sha256 回读）：M1 摘掉起草白名单校验（⇒ 未注册动作那条红）；
M2 把 `status` 塞回 INSERT 列清单（⇒ 模板形状那条红 + 真库档 1143）。
"""

from __future__ import annotations

import json
import os

import pytest

from app import db_ops, ops_actions, ops_events
from jobs import ops_diagnose as ops_job

# ---------------------------------------------------------------------------
# 纯逻辑档
# ---------------------------------------------------------------------------

#: 🔴 列清单逐字 = `upgrade-ops-user.sql` G-29（9 列）。任何一列的增减都会改变授权面。
G29_COLUMNS = ["incident_id", "version", "action", "preconditions", "params",
               "risk_level", "risk_hint", "reason", "created_by"]

#: 授权外列（⛔ 出现即 1143）：DDL 默认兜住的 status/资格位 + 审批三列 + 生成列
FORBIDDEN_COLUMNS = ["status", "approval_eligible", "approved_by", "approved_at",
                     "approved_command_digest", "plan_active"]


def _insert_columns(sql: str) -> list[str]:
    inside = sql[sql.index("(") + 1: sql.index(")")]
    return [column.strip().strip("`") for column in inside.split(",")]


def test_plan_insert_columns_are_exactly_the_authorised_nine():
    """起草语句的列清单 = G-29 授权面本身；⛔ 多一列就 1143，⛔ 少一列就丢信息。"""
    assert _insert_columns(db_ops.SQL_REPAIR_PLAN_INSERT) == G29_COLUMNS


def test_plan_insert_never_carries_status_nor_approval_columns():
    """🔴 v1.15 十二轮 P0-2：`status` **不在** mall-ai 的列级 INSERT 清单里。

    列级 INSERT 只决定"能不能赋值"、不限定值域 ⇒ 语句里带上 `status` 就等于能插出
    「一出生就是 APPROVED」的计划，整条审批链被绕过。资格位/审批三列同理。
    """
    columns = _insert_columns(db_ops.SQL_REPAIR_PLAN_INSERT)
    for forbidden in FORBIDDEN_COLUMNS:
        assert forbidden not in columns, f"起草语句不得出现授权外列：{forbidden}"


def test_draft_spec_reads_risk_level_and_preconditions_from_registry():
    """起草所需的 `risk_level`（服务端定档）与 `preconditions`（计划时快照）只有注册表一个来源。"""
    spec = ops_actions.draft_spec("reconcile_order_payment")
    assert spec is not None
    assert spec["risk_level"] == 2
    assert spec["preconditions"] == {
        "订单存在且 delete_status=0": True, "status=0（待付款）": True, "通道查单 TRADE_SUCCESS": True,
        "通道金额 == pay_amount（逐分）": True, "事实有效期 ≤60s（锁后 CAS 前再查）": True}


def test_draft_preconditions_serialize_as_json_object_for_digest():
    """🔴 MO-M7q（7f-I）判据：计划行 `preconditions` 必须是 **JSON 对象**。

    摘要函数 `ops_compute_command_digest` 的 v1 编码对数组 `SIGNAL`「params/preconditions 顶层必须是
    JSON 对象」——端到端 run 14 预检 `command_digest_computable=false` 的真因即此（起草侧原写数组）。
    """
    spec = ops_actions.draft_spec("reconcile_order_payment")
    dumped = json.dumps(spec["preconditions"], ensure_ascii=False, default=str)
    assert dumped.startswith("{") and dumped.endswith("}"), f"不是 JSON 对象：{dumped[:80]}"
    assert json.loads(dumped) == {k: True for k in (
        "订单存在且 delete_status=0", "status=0（待付款）", "通道查单 TRADE_SUCCESS",
        "通道金额 == pay_amount（逐分）", "事实有效期 ≤60s（锁后 CAS 前再查）")}


def test_draft_spec_refuses_unregistered_and_disabled_actions():
    """起草白名单 = 注册表里 `enabled=true` 的动作（`ops_actions` 顶部口径）：未注册与未启用都拒。"""
    assert ops_actions.draft_spec("no_such_action_at_all") is None
    # 已注册但 enabled=false（reconcile_receive_status，status=needs_guard）⇒ 同样不在起草白名单
    # （🔴 卡 M11 第五件：负样本从 `run_timeout_cancel_sweep` 换成它 —— 前者已翻 `enabled=true`）
    assert ops_actions.action_status("reconcile_receive_status") is not None
    assert ops_actions.draft_spec("reconcile_receive_status") is None


def test_reconcile_action_params_contract_declares_amount():
    """🔴 MO-M7r（7f-J）判据：`reconcile_order_payment` 的 params 契约必须声明 `amount`。

    缺口（端到端 run 15 首次定位）：`plan.params` 只有 `order_id`、缺 `amount` ⇒ portal
    `OpsReconcileServiceImpl.readAmount` 读冻结快照的 `amount` 得空 ⇒ `new BigDecimal(null)` 抛/比不齐
    ⇒ 拒执 409 ⇒ 执行 `NOT_EFFECTIVE`。而注册表 `params_schema.fields` 原先只声明 `order_id` ⇒
    7f-H 的注入缝（`_render_actions`）也不会把它带给规划师。
    """
    fields = ops_actions.action_param_map()["reconcile_order_payment"]
    names = [str(f.get("name")) for f in fields]
    assert names[:2] == ["order_id", "amount"], f"契约缺 amount：{names}"
    amounts = [f for f in fields if f.get("name") == "amount"]
    assert amounts[0].get("required") is True and amounts[0].get("type") == "decimal"


class _DraftSpy:
    """假 runtime 的起草口：记账 + 可指定返回值/异常（与真实 adapter 同形）。"""

    def __init__(self, *, plan_id: int | None = 88, boom: Exception | None = None) -> None:
        self.plan_id = plan_id
        self.boom = boom
        self.calls: list[dict] = []

    def draft_plan(self, *, incident_id, action, preconditions, params, risk_level,
                   risk_hint, reason) -> int | None:
        self.calls.append({"incident_id": incident_id, "action": action,
                           "preconditions": preconditions, "params": params,
                           "risk_level": risk_level, "risk_hint": risk_hint, "reason": reason})
        if self.boom is not None:
            raise self.boom
        return self.plan_id


class _EventSpy:
    def __init__(self) -> None:
        self.events: list[dict] = []

    def append(self, event: dict) -> dict:
        self.events.append(event)
        return event


def test_best_effort_draft_passes_registry_fields_and_emits_created_event():
    """正案：草稿合法 ⇒ 按注册表定档起草 + 落 `repair_plan_created`。"""
    spy, events = _DraftSpy(), _EventSpy()
    plan_id = ops_job.draft_plan_best_effort(
        runtime=spy, events=events, run_id=9, incident_id=7,
        draft={"action": "reconcile_order_payment", "params": {"order_id": 11},
               "reason": "通道已扣款", "risk_hint": "L2"})
    assert plan_id == 88
    assert len(spy.calls) == 1
    assert spy.calls[0]["incident_id"] == 7 and spy.calls[0]["action"] == "reconcile_order_payment"
    assert spy.calls[0]["risk_level"] == 2                       # 来自注册表，⛔ 不是模型给的
    assert len(spy.calls[0]["preconditions"]) == 5               # 计划时快照
    assert spy.calls[0]["params"] == {"order_id": 11}
    assert spy.calls[0]["risk_hint"] == "L2" and spy.calls[0]["reason"] == "通道已扣款"
    assert [e["event"] for e in events.events] == ["repair_plan_created"]
    assert events.events[0]["data"]["planId"] == 88


def test_best_effort_draft_skips_unregistered_action_without_touching_db():
    """🔴 04 §A6：Agent 引用注册表外的动作名一律拒 ⇒ 一行都不落、也不发事件。"""
    spy, events = _DraftSpy(), _EventSpy()
    plan_id = ops_job.draft_plan_best_effort(
        runtime=spy, events=events, run_id=9, incident_id=7,
        draft={"action": "not_a_registered_action", "params": {}})
    assert plan_id is None
    assert spy.calls == [] and events.events == []


def test_best_effort_draft_is_noop_without_a_draft():
    """诊断没产出动作建议（如启用档外）⇒ 不起草、不报错（MO-M7f 之前就是这个行为）。"""
    spy, events = _DraftSpy(), _EventSpy()
    assert ops_job.draft_plan_best_effort(runtime=spy, events=events, run_id=9,
                                         incident_id=7, draft=None) is None
    assert spy.calls == [] and events.events == []


def test_best_effort_draft_failure_does_not_raise():
    """起草失败只记日志：run 的终态由诊断结果决定，⛔ 不被旁账写入带崩（与心跳续租同一条口径）。"""
    spy, events = _DraftSpy(boom=RuntimeError("boom")), _EventSpy()
    plan_id = ops_job.draft_plan_best_effort(
        runtime=spy, events=events, run_id=9, incident_id=7,
        draft={"action": "reconcile_order_payment", "params": {}})
    assert plan_id is None and events.events == []


# ---------------------------------------------------------------------------
# 真库档
# ---------------------------------------------------------------------------

REAL_DB_ENV = "MALL_OPS_TEST_MYSQL"


@pytest.fixture(scope="module")
def real_cfg():
    url = os.environ.get(REAL_DB_ENV, "")
    if not url:
        pytest.skip(f"未提供 {REAL_DB_ENV}（真库档只在专属容器上跑：bash .qoder-tmp/m5d2/ops_procdb.sh up）")
    cfg = db_ops.DbConfig.from_mysql_url(url)
    if cfg.host in ("127.0.0.1", "localhost") and cfg.port == 3307 and cfg.database == "mall":
        pytest.fail("MALL_OPS_TEST_MYSQL 指向本机评测事实源（cm-mysql 3307/mall）——拒绝执行（安全联锁）")
    return cfg


@pytest.fixture()
def live(real_cfg):
    """一笔 writer 连接 + 自造行清账本（teardown 按 incident_id 删净）。"""
    conn = db_ops.open_writer(real_cfg)
    made: list[int] = []
    yield conn, made
    with conn.cursor() as cur:
        for incident_id in made:
            cur.execute("DELETE FROM ops_repair_plan WHERE incident_id = %s", (incident_id,))
    conn.close()


def _read_plans(conn, incident_id: int) -> list[dict]:
    with conn.cursor() as cur:
        cur.execute("SELECT * FROM ops_repair_plan WHERE incident_id = %s ORDER BY version", (incident_id,))
        return list(cur.fetchall())


def test_live_draft_lands_plan_ready_row(live):
    """阳性格：一行真落库，且 `status` 只能取 DDL 默认 PLAN_READY(1)（语句里根本没这一列）。"""
    conn, made = live
    incident_id = 770001
    made.append(incident_id)
    plan_id = db_ops.draft_repair_plan(
        conn, incident_id=incident_id, action="reconcile_order_payment",
        preconditions={"订单存在且 delete_status=0": True}, params={"order_id": 11},
        risk_level=2, risk_hint="L2", reason="通道已扣款", created_by="agent")
    assert plan_id is not None
    rows = _read_plans(conn, incident_id)
    assert len(rows) == 1
    row = rows[0]
    assert int(row["id"]) == plan_id
    assert int(row["status"]) == 1               # PLAN_READY —— 授权面 + DDL 默认双兜住
    assert int(row["version"]) == 1
    assert int(row["approval_eligible"]) == 0
    assert row["approved_by"] is None and row["approved_at"] is None
    assert row["approved_command_digest"] is None
    assert int(row["plan_active"]) == incident_id   # 生成列：非终态 ⇒ 占住活动唯一键
    assert row["action"] == "reconcile_order_payment" and int(row["risk_level"]) == 2
    assert row["risk_hint"] == "L2" and row["reason"] == "通道已扣款"
    assert row["created_by"] == "agent"
    assert json.loads(row["preconditions"]) == {"订单存在且 delete_status=0": True}
    assert json.loads(row["params"]) == {"order_id": 11}


def test_live_version_increases_after_terminal(live):
    """终态（STALE）让出活动唯一键 ⇒ 同 incident 可再起草，版号递增（`uk_ops_plan_version`）。"""
    conn, made = live
    incident_id = 770002
    made.append(incident_id)
    first = db_ops.draft_repair_plan(
        conn, incident_id=incident_id, action="reconcile_order_payment",
        preconditions={}, params={"order_id": 11}, risk_level=2)
    with conn.cursor() as cur:      # 直接推到终态（TP 里这一步由 ops_plan_transition 走）
        cur.execute("UPDATE ops_repair_plan SET status = 10 WHERE id = %s", (first,))
    second = db_ops.draft_repair_plan(
        conn, incident_id=incident_id, action="reconcile_order_payment",
        preconditions={}, params={"order_id": 11}, risk_level=2)
    rows = _read_plans(conn, incident_id)
    assert [int(r["version"]) for r in rows] == [1, 2]
    assert int(rows[1]["id"]) == second and int(rows[1]["status"]) == 1


def test_live_draft_refused_while_active_plan_exists(live):
    """🔴 一 incident 一活动计划：已有非终态行 ⇒ 第二次起草放弃（返回 None、库里仍只有一行）。"""
    conn, made = live
    incident_id = 770003
    made.append(incident_id)
    assert db_ops.draft_repair_plan(
        conn, incident_id=incident_id, action="reconcile_order_payment",
        preconditions={}, params={"order_id": 11}, risk_level=2) is not None
    assert db_ops.draft_repair_plan(
        conn, incident_id=incident_id, action="reconcile_order_payment",
        preconditions={}, params={"order_id": 12}, risk_level=2) is None
    assert len(_read_plans(conn, incident_id)) == 1


def test_live_best_effort_refuses_unregistered_action(live):
    """真库档负向 + 阳性对照：同一路径下合法动作落一行，未注册动作一行都不落。"""
    conn, made = live
    positive_id, negative_id = 770004, 770005
    made += [positive_id, negative_id]

    class _ConnRuntime:
        def __init__(self, conn):
            self._conn = conn

        def draft_plan(self, *, incident_id, action, preconditions, params, risk_level,
                       risk_hint, reason):
            return db_ops.draft_repair_plan(
                self._conn, incident_id=incident_id, action=action, preconditions=preconditions,
                params=params, risk_level=risk_level, risk_hint=risk_hint, reason=reason)

    runtime, events = _ConnRuntime(conn), _EventSpy()
    good = ops_job.draft_plan_best_effort(
        runtime=runtime, events=events, run_id=9, incident_id=positive_id,
        draft={"action": "reconcile_order_payment", "params": {"order_id": 11}})
    bad = ops_job.draft_plan_best_effort(
        runtime=runtime, events=events, run_id=9, incident_id=negative_id,
        draft={"action": "not_a_registered_action", "params": {"order_id": 11}})
    assert good is not None and bad is None
    assert len(_read_plans(conn, positive_id)) == 1
    assert _read_plans(conn, negative_id) == []
    assert [e["event"] for e in events.events] == ["repair_plan_created"]
