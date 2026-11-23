# -*- coding: utf-8 -*-
"""观测 trace span 派生器（P5-1）：从现有表派生阶段 span，不埋点、不造数据。

基本约束：
1. **纯函数派生**：`derive_order_spans` 只读订单行字典，产出 span 草稿；零 IO、零时钟依赖
   （时间全部来自来源行的列值，⛔ 不用 now() 补时间——那是造假）。
2. **缺段明示**：订单状态机断定不可能发生的阶段标 SKIPPED（无时间）；应有而无的矛盾态标 MISSING；
   进行中的段标 PENDING（end 为 NULL）。语义见 `document/sql/upgrade-ops-tables.sql` §3.21。
3. **来源可寻址**：每条 span 的 source_ref 只放「表:键」（如 oms_order:123），禁业务载荷——
   waterfall 面要的是指针不是数据副本。
4. 词表就是契约：新阶段名必须连着派生器、ops_trace_span.span_name 注释与展示面三处一起改，
   不许先造名后找语义。
"""

from __future__ import annotations

import dataclasses
from typing import Any

#: 订单生命周期阶段词表（首版五段）。订单域没有独立的状态转移时间列的阶段（如 close/cancel）
#: 刻意不进词表——oms_order.modify_time 是最后修改时刻不是关闭时刻，拿它充当 end 是编数据。
ORDER_SPAN_PHASES: tuple[str, ...] = ("create", "pay", "deliver", "receive", "comment")

#: oms_order.status 取值：0 待付款 / 1 待发货 / 2 已发货 / 3 已完成 / 4 已关闭 / 5 无效订单。
_ORDER_STATUS_UNPAID = 0
_ORDER_STATUS_SHIPPED = 2
_ORDER_STATUS_DONE = 3
_ORDER_STATUS_CLOSED = {4, 5}


@dataclasses.dataclass(frozen=True)
class SpanDraft:
    """单条 span 草稿（派生器出参，UPSERT 前的形状）。start/end 为 None = 不造时间。"""

    span_name: str
    span_index: int
    start_time: Any = None
    end_time: Any = None
    status: str = "PENDING"
    parent_span_name: str | None = None
    source_ref: str | None = None


def _phase(order: dict[str, Any], name: str, time_value: Any,
           *, pending_when: bool, missing_when: bool, skipped_when: bool) -> SpanDraft:
    """单阶段统一判定：时间列有值=OK；否则按三个谓词归 PENDING/MISSING/SKIPPED（缺段明示）。"""
    if time_value is not None:
        return SpanDraft(name, 0, time_value, time_value, "OK",
                         source_ref=f"oms_order:{order.get('id')}")
    if missing_when:
        return SpanDraft(name, 0, None, None, "MISSING",
                         source_ref=f"oms_order:{order.get('id')}")
    if skipped_when:
        return SpanDraft(name, 0, None, None, "SKIPPED",
                         source_ref=f"oms_order:{order.get('id')}")
    if pending_when:
        return SpanDraft(name, 0, None, None, "PENDING",
                         source_ref=f"oms_order:{order.get('id')}")
    # 词表阶段没有谓词命中：矛盾态兜底按 MISSING（明示缺段，不静默）
    return SpanDraft(name, 0, None, None, "MISSING",
                     source_ref=f"oms_order:{order.get('id')}")


def derive_order_spans(order: dict[str, Any]) -> list[SpanDraft]:
    """从 oms_order 单行派生订单生命周期 span（首版五段，见 ORDER_SPAN_PHASES 词表）。

    判定基准（每段独立）：时间列有值 ⇒ OK；无值时按「状态机说它该不该/能不能发生」归档——
    status=0 的下游段是 PENDING、已关闭/无效单的未到达段是 SKIPPED、
    状态列声称已到某阶段而对应时间列为空是 MISSING（矛盾态=缺段明示）。
    """
    status = order.get("status")
    closed = status in _ORDER_STATUS_CLOSED
    pay = _phase(order, "pay", order.get("payment_time"),
                 pending_when=status == _ORDER_STATUS_UNPAID,
                 missing_when=not closed and status is not None and status >= 1 and order.get("payment_time") is None,
                 skipped_when=closed)
    deliver = _phase(order, "deliver", order.get("delivery_time"),
                     pending_when=status in (0, 1),
                     missing_when=not closed and status is not None and status >= _ORDER_STATUS_SHIPPED
                     and order.get("delivery_time") is None,
                     skipped_when=closed)
    receive = _phase(order, "receive", order.get("receive_time"),
                     pending_when=status in (0, 1, _ORDER_STATUS_SHIPPED),
                     missing_when=not closed and status == _ORDER_STATUS_DONE
                     and order.get("receive_time") is None,
                     skipped_when=closed)
    comment = _phase(order, "comment", order.get("comment_time"),
                     pending_when=status in (0, 1, _ORDER_STATUS_SHIPPED, _ORDER_STATUS_DONE),
                     missing_when=False,
                     skipped_when=closed)

    drafts = [
        SpanDraft("create", 0, order.get("create_time"), order.get("create_time"), "OK",
                  source_ref=f"oms_order:{order.get('id')}"),
        pay, deliver, receive, comment,
    ]
    # span_index 按词表序写定（展示面 waterfall 的纵序），与派生顺序一一对应
    return [dataclasses.replace(d, span_index=i) for i, d in enumerate(drafts)]


# ---------------- AGENT_RUN 域（P5-3）：诊断/工作流 run 的步级 span ----------------

#: ops_workflow_run.status 取值映射：RUNNING/STEP_VERIFYING 未决、DONE 成功、BLOCKED 转人工（失败终止）、
#: CANCELLED 人取消（不会继续）。数字与 upgrade-ops-tables.sql §3.x 的列注释逐一对齐。
_RUN_STATUS = {1: "PENDING", 2: "PENDING", 4: "OK", 5: "FAILED", 6: "SKIPPED"}

#: ops_workflow_step.status 取值映射：PENDING/RUNNING/WAITING_APPROVAL 未决、VERIFIED 成功、
#: FAILED/ESCALATED 失败、SKIPPED 人工签字跳过（P1-4）。
_STEP_STATUS = {1: "PENDING", 2: "PENDING", 3: "PENDING", 4: "OK", 5: "FAILED", 6: "FAILED", 7: "SKIPPED"}


def derive_workflow_run_spans(run: dict[str, Any], steps: list[dict[str, Any]]) -> list[SpanDraft]:
    """从 ops_workflow_run + ops_workflow_step 行派生 AGENT_RUN 域 span（P5-3）。

    ⚠️ 时间粒度取舍（诚实声明，不是精确起止）：工作流表没有步级独立起止列，
    这里用行的 create_time/update_time（行创建 / 最后状态变更）充当 span 两端——
    状态判定逐格照实（_STEP_STATUS 映射），时间只表示「该行存在的那段窗口」，
    waterfall 面必须按这个粒度解读，不许冒充精确计时。
    """
    run_status = _RUN_STATUS.get(run.get("status"))
    drafts = [
        SpanDraft("run_create", 0, run.get("create_time"), run.get("create_time"), "OK",
                  source_ref=f"ops_workflow_run:{run.get('id')}"),
        SpanDraft("run_overall", 1, run.get("create_time"), run.get("update_time"),
                  run_status or "MISSING", source_ref=f"ops_workflow_run:{run.get('id')}"),
    ]
    for step in sorted(steps, key=lambda s: s.get("step_no") or 0):
        action = str(step.get("action_id") or "unknown")
        drafts.append(SpanDraft(
            f"step_{step.get('step_no')}_{action}",
            1 + int(step.get("step_no") or 0),
            step.get("create_time"), step.get("update_time"),
            _STEP_STATUS.get(step.get("status")) or "MISSING",
            parent_span_name="run_overall",
            source_ref=f"ops_workflow_step:{step.get('id')}",
        ))
    return drafts

