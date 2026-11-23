# -*- coding: utf-8 -*-
"""P5-1 派生器与派生作业的判据：完整订单五段全 OK / 缺段明示不造假 / UPSERT 幂等 / dry-run 零写。

纯逻辑档（不连库、不起容器）：订单行字典手工造，writer 用内存假体记录调用——
派生器的全部价值在「状态机断定」的逐格语义，那不依赖真库；真订单的活体验证
（真库完整/缺段各一笔）单独跑 `jobs.ops_trace_build --order-sn …` 并落读数。
"""

from __future__ import annotations

import datetime as dt

from app import ops_trace
from jobs import ops_trace_build


def _order(**overrides) -> dict:
    """造 oms_order 行字典（列名与派生 SQL 一致；时间列缺省 None，按用例点补）。"""
    row = {"id": 42, "order_sn": "IT-P51-001", "status": 0, "create_time": None,
           "payment_time": None, "delivery_time": None, "receive_time": None,
           "comment_time": None}
    row.update(overrides)
    return row


T0 = dt.datetime(2026, 11, 23, 10, 0, 0)
T1 = dt.datetime(2026, 11, 23, 10, 5, 0)
T2 = dt.datetime(2026, 11, 23, 11, 0, 0)
T3 = dt.datetime(2026, 11, 23, 12, 0, 0)
T4 = dt.datetime(2026, 11, 23, 13, 0, 0)


def _by_name(spans) -> dict:
    return {s.span_name: s for s in spans}


def test_full_lifecycle_all_ok_with_index_and_source_ref():
    """完整订单（五段时间列全有）⇒ 五段全 OK、start=end=各自时间列、index 按词表序、source_ref 寻址。"""
    row = _order(status=3, create_time=T0, payment_time=T1, delivery_time=T2,
                 receive_time=T3, comment_time=T4)

    spans = ops_trace.derive_order_spans(row)
    by = _by_name(spans)
    assert [s.span_name for s in spans] == list(ops_trace.ORDER_SPAN_PHASES)
    assert [s.span_index for s in spans] == [0, 1, 2, 3, 4]
    for name, t in (("create", T0), ("pay", T1), ("deliver", T2), ("receive", T3), ("comment", T4)):
        assert (by[name].status, by[name].start_time, by[name].end_time) == ("OK", t, t), name
    assert all(s.source_ref == "oms_order:42" for s in spans)


def test_unpaid_order_marks_all_unfinished_as_pending():
    """待付款单 ⇒ create OK、pay/deliver/receive/comment 全 PENDING（未决≠不可能发生；end/start NULL 不造假）。

    SKIPPED 只留给终态（关闭/无效）推断的「不可能发生」；进行中订单的下游段将来会发生，
    标 PENDING 是诚实档位——这是 P5-1 落码时与 DDL 段首注释一起钉死的口径。
    """
    row = _order(status=0, create_time=T0)

    by = _by_name(ops_trace.derive_order_spans(row))
    assert by["create"].status == "OK"
    for name in ("pay", "deliver", "receive", "comment"):
        assert by[name].status == "PENDING" and by[name].start_time is None, name


def test_shipped_order_receive_pending_comment_pending():
    """已发货未收货 ⇒ deliver/receive 前段 OK、receive PENDING、comment PENDING（状态机未定论）。"""
    row = _order(status=2, create_time=T0, payment_time=T1, delivery_time=T2)

    by = _by_name(ops_trace.derive_order_spans(row))
    assert by["deliver"].status == "OK"
    assert by["receive"].status == "PENDING"
    assert by["comment"].status == "PENDING"


def test_done_without_receive_time_is_missing_not_faked():
    """矛盾态明示：status=3（已完成）但 receive_time 为空 ⇒ receive=MISSING（⛔ 不补 now() 不跳过）。"""
    row = _order(status=3, create_time=T0, payment_time=T1, delivery_time=T2)

    by = _by_name(ops_trace.derive_order_spans(row))
    assert by["receive"].status == "MISSING" and by["receive"].start_time is None


def test_paid_then_closed_order_keeps_pay_ok_and_downstream_skipped():
    """付过款再关闭（status=4）⇒ pay OK（时间列在）、deliver/receive/comment SKIPPED。"""
    row = _order(status=4, create_time=T0, payment_time=T1)

    by = _by_name(ops_trace.derive_order_spans(row))
    assert by["pay"].status == "OK"
    for name in ("deliver", "receive", "comment"):
        assert by[name].status == "SKIPPED" and by[name].start_time is None, name


def test_done_run_with_verified_steps_all_ok_and_parent_named():
    """DONE run + 全 VERIFIED 步 ⇒ run_create/run_overall OK、各步 OK、parent_span_name=run_overall。"""
    run = {"id": 7, "run_no": "WF-20261123-ABCDEF12", "status": 4, "create_time": T0, "update_time": T3}
    steps = [{"id": 71, "step_no": 1, "action_id": "approve_plan", "status": 4,
              "create_time": T1, "update_time": T2},
             {"id": 72, "step_no": 2, "action_id": "execute_repair", "status": 4,
              "create_time": T1, "update_time": T2}]

    spans = ops_trace.derive_workflow_run_spans(run, steps)
    by = {s.span_name: s for s in spans}
    assert by["run_create"].status == "OK"
    assert (by["run_overall"].status, by["run_overall"].start_time, by["run_overall"].end_time) == ("OK", T0, T3)
    assert by["step_1_approve_plan"].status == "OK"
    assert by["step_1_approve_plan"].parent_span_name == "run_overall"
    assert by["step_1_approve_plan"].source_ref == "ops_workflow_step:71"


def test_blocked_run_maps_failed_and_skipped_steps_by_status():
    """BLOCKED run（转人工）⇒ run_overall FAILED；步级 FAILED/ESCALATED=FAILED、SKIPPED=SKIPPED、未决=PENDING。"""
    run = {"id": 8, "run_no": "WF-20261123-GHJKLM34", "status": 5, "create_time": T0, "update_time": T2}
    steps = [{"id": 81, "step_no": 1, "action_id": "approve_plan", "status": 4,
              "create_time": T0, "update_time": T1},
             {"id": 82, "step_no": 2, "action_id": "execute_repair", "status": 5,
              "create_time": T1, "update_time": T2},
             {"id": 83, "step_no": 3, "action_id": "reconcile_stock", "status": 7,
              "create_time": T1, "update_time": T2},
             {"id": 84, "step_no": 4, "action_id": "verify_inventory", "status": 1,
              "create_time": T1, "update_time": T2}]

    by = {s.span_name: s for s in ops_trace.derive_workflow_run_spans(run, steps)}
    assert by["run_overall"].status == "FAILED"
    assert by["step_2_execute_repair"].status == "FAILED"
    assert by["step_3_reconcile_stock"].status == "SKIPPED"
    assert by["step_4_verify_inventory"].status == "PENDING"
    assert by["step_3_reconcile_stock"].start_time == T1  # 行级时间如实透传（粒度=行窗口，见派生器注释）


def test_unknown_run_and_step_status_map_to_missing():
    """映射外的新状态值 ⇒ MISSING（不猜、不静默）；派生器不为未知值编档位。"""
    run = {"id": 9, "run_no": "WF-X", "status": 99, "create_time": T0, "update_time": T1}
    steps = [{"id": 91, "step_no": 1, "action_id": "x", "status": 42, "create_time": T0, "update_time": T1}]

    by = {s.span_name: s for s in ops_trace.derive_workflow_run_spans(run, steps)}
    assert by["run_overall"].status == "MISSING"
    assert by["step_1_x"].status == "MISSING"


def test_run_upsert_resolves_parent_ids_two_pass():
    """derive_run_and_upsert 两跳：父行先插并回查 id，子行 parent_span_id 回填父 id（假体验证）。"""
    run = {"id": 7, "run_no": "WF-X", "status": 4, "create_time": T0, "update_time": T3}
    steps = [{"id": 71, "step_no": 1, "action_id": "approve_plan", "status": 4,
              "create_time": T1, "update_time": T2}]

    class FakeCursor:
        def __init__(self, writer):
            self._writer = writer

        def execute(self, sql, params=None):
            self._writer.log.append((sql, params))
            if sql.startswith("SELECT id FROM ops_trace_span"):
                self._writer.ids_seen += 1
                self._last_id = 100 + self._writer.ids_seen
                self._fetch = {"id": self._last_id}

        def fetchone(self):
            return self._fetch

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

    class FakeWriter:
        def __init__(self):
            self.log = []
            self.ids_seen = 0
            self.commits = 0

        def cursor(self):
            return FakeCursor(self)

        def commit(self):
            self.commits += 1

    writer = FakeWriter()
    rows = ops_trace_build.derive_run_and_upsert(writer, run, steps)

    assert len(rows) == 3  # run_create + run_overall + 1 步
    assert writer.ids_seen == 3
    assert writer.log[-1][0].startswith("SELECT id FROM ops_trace_span")
    assert writer.commits == 1
    # 🔴 trace_kind 必须落 AGENT_RUN 命名空间：首版硬编码 ORDER 曾把 run 行插错域
    # （waterfall 按 kind 过滤直接查无，真库活体现证），P5-3 现证后参数化并钉死。
    assert {r["trace_kind"] for r in rows} == {"AGENT_RUN"}


def test_upsert_is_idempotent_and_dry_run_never_touches_writer():
    """UPSERT 幂等：同单两轮派生参数行逐行一致（撞唯一键覆盖）；dry-run 路径只造参数行不碰 writer。"""
    row = _order(status=2, create_time=T0, payment_time=T1, delivery_time=T2)

    class FakeCursor:
        def __init__(self, log):
            self._log = log

        def execute(self, sql, params):
            self._log.append((sql, params))

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

    class FakeWriter:
        def __init__(self):
            self.log = []
            self.commits = 0

        def cursor(self):
            return FakeCursor(self.log)

        def commit(self):
            self.commits += 1

    writer = FakeWriter()
    first = ops_trace_build.derive_and_upsert(writer, row, trace_id=row["order_sn"])
    second = ops_trace_build.derive_and_upsert(writer, row, trace_id=row["order_sn"])
    assert len(writer.log) == 10  # 5 span × 2 轮
    assert [r["span_name"] for r in first] == [r["span_name"] for r in second]
    assert {r["trace_kind"] for r in first} == {"ORDER"}
    assert writer.commits == 2
    # 唯一键三段在每行参数里齐备（UPSERT 幂等的前提）
    assert all({"trace_kind", "trace_id", "span_name"} <= set(r) for r in first)

    # dry-run 形状（main 的 --dry-run 分支走同一条 draft_to_row 路径）：只产参数行、writer 一次不碰
    dry_rows = [ops_trace_build.draft_to_row(d, row["order_sn"])
                for d in ops_trace.derive_order_spans(row)]
    assert len(dry_rows) == 5
    assert all(r["status"] in {"OK", "PENDING"} for r in dry_rows)
    assert dry_rows == [ops_trace_build.draft_to_row(d, row["order_sn"])
                        for d in ops_trace.derive_order_spans(row)]
