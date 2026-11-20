# -*- coding: utf-8 -*-
"""人工发起修复计划的起草服务（P1-1）。

边界：本模块只**起草** `PLAN_READY(1)` 计划，不审批、不执行；写入仍走
`db_ops.draft_repair_plan`（`ops_writer` 的 9 列 INSERT）。admin 侧不持有
`ops_repair_plan` 的 INSERT 权限，只做代理——「计划唯一写入者 = mall-ai」
这条 v1.14 约束不变。

人工口比 Agent 起草多三道校验：
1) 事件存在且处于活动态（OPEN/IN_PROGRESS/WAITING_REPAIR/ESCALATED）；
2) 动作必须 enabled 且不是只读档（只读旗标没有执行器，建了也执行不了）；
3) 参数按注册表 `params_schema.fields` 校验，避免把摘要算不出来的计划写进库。
"""

from __future__ import annotations

import json
import logging
from decimal import Decimal, InvalidOperation
from typing import Any, Mapping

import pymysql

from app import db_ops, ops_actions

LOGGER = logging.getLogger("mall-ai.ops_manual_plan")

#: 活动事件状态：与 `ops_rules.ACTIVE_STATUSES` 同源（ESCALATED 也算活动）。
ACTIVE_INCIDENT_STATUSES = (1, 2, 3, 5)

#: 审计表 event_key 前缀；同一 Idempotency-Key 的重放靠它寻址。
AUDIT_EVENT_PREFIX = "plan-create:"

#: 允许的人工起草审计动作名；审计表 action 是 VARCHAR，不新增枚举表。
AUDIT_ACTION = "PLAN_CREATE"


class ManualPlanError(Exception):
    """可映射为 HTTP 的业务错误；message 直接回给调用方，⛔ 不带 SQL/异常原文。"""

    def __init__(self, code: str, status: int, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.status = status
        self.message = message


class ManualPlanDbUnavailable(RuntimeError):
    """数据库不可用；路由层统一映射为 503，不暴露连接串/口令。"""


def _param_name(field: Mapping[str, Any]) -> str:
    return str(field.get("name") or "").strip()


def _as_decimal(value: Any) -> Decimal | None:
    if isinstance(value, bool) or value is None:
        return None
    try:
        return Decimal(str(value))
    except (InvalidOperation, ValueError):
        return None


def validate_manual_params(action: str, params: Mapping[str, Any] | None, *,
                           configured: str | None = None) -> list[str]:
    """按注册表 `params_schema.fields` 校验人工传入的参数；返回可读错误列表（空 = 通过）。

    只校验契约层（必填/类型/范围/长度/标度），业务事实（订单是否存在、状态是否允许）
    留给 portal 写口与网关——本层不做跨服务查询，也不替业务规则下结论。
    """
    fields = ops_actions.action_param_map(configured).get(action) or []
    if not fields:
        return [f"动作 {action} 没有可用的参数契约"]
    got = dict(params or {})
    known = {_param_name(f) for f in fields if _param_name(f)}
    unknown = sorted(set(got) - known)
    errors: list[str] = [f"未声明的参数：{name}" for name in unknown]

    for field in fields:
        name = _param_name(field)
        if not name:
            continue
        required = bool(field.get("required"))
        value = got.get(name)
        if value is None or (isinstance(value, str) and value.strip() == ""):
            if required:
                errors.append(f"{name}: 必填")
            continue

        ftype = str(field.get("type") or "")
        if ftype in ("int", "long"):
            if isinstance(value, bool) or not isinstance(value, int):
                errors.append(f"{name}: 必须是整数")
                continue
            lo, hi = field.get("min"), field.get("max")
            if isinstance(lo, (int, float)) and value < lo:
                errors.append(f"{name}: 小于最小值 {lo}")
            if isinstance(hi, (int, float)) and value > hi:
                errors.append(f"{name}: 大于最大值 {hi}")
        elif ftype == "decimal":
            dec = _as_decimal(value)
            if dec is None:
                errors.append(f"{name}: 必须是数字")
                continue
            scale = field.get("scale")
            if isinstance(scale, int) and scale >= 0:
                exponent = dec.as_tuple().exponent
                if isinstance(exponent, int) and -exponent > scale:
                    errors.append(f"{name}: 小数位超过 {scale}")
            lo, hi = _as_decimal(field.get("min")), _as_decimal(field.get("max"))
            if lo is not None and dec < lo:
                errors.append(f"{name}: 小于最小值 {lo}")
            if hi is not None and dec > hi:
                errors.append(f"{name}: 大于最大值 {hi}")
        elif ftype == "string":
            if not isinstance(value, str):
                errors.append(f"{name}: 必须是字符串")
                continue
            limit = field.get("maxLength")
            if isinstance(limit, int) and limit > 0 and len(value) > limit:
                errors.append(f"{name}: 长度超过 {limit}")
        elif ftype == "bool":
            if not isinstance(value, bool):
                errors.append(f"{name}: 必须是布尔值")
        elif ftype == "enum":
            if not isinstance(value, str):
                errors.append(f"{name}: 必须是字符串枚举")
                continue
            values = field.get("values")
            if isinstance(values, list) and values and value not in values:
                errors.append(f"{name}: 不在枚举 {values}")
        else:
            errors.append(f"{name}: 注册表类型 {ftype!r} 不受支持")
    return errors


def _load_incident(reader: pymysql.connections.Connection, incident_no: str) -> dict[str, Any] | None:
    with reader.cursor() as cur:
        cur.execute(
            "SELECT id, incident_no, status FROM ops_incident WHERE incident_no = %s",
            (incident_no,))
        return cur.fetchone()


def _load_plan(writer: pymysql.connections.Connection, plan_id: int) -> dict[str, Any] | None:
    with writer.cursor() as cur:
        cur.execute(
            "SELECT id, incident_id, version, action, risk_level, status, created_by"
            " FROM ops_repair_plan WHERE id = %s", (plan_id,))
        return cur.fetchone()


def _find_audit(writer: pymysql.connections.Connection, event_key: str) -> dict[str, Any] | None:
    with writer.cursor() as cur:
        cur.execute(
            "SELECT detail FROM ops_audit_event WHERE event_key = %s", (event_key,))
        row = cur.fetchone()
    if not row:
        return None
    detail = row.get("detail")
    if isinstance(detail, (str, bytes)):
        try:
            detail = json.loads(detail)
        except (TypeError, ValueError):
            return None
    return detail if isinstance(detail, dict) else None


def _write_audit(writer: pymysql.connections.Connection, *, incident_id: int, actor: str,
                 detail: dict[str, Any], event_key: str) -> bool:
    """写一条人工起草审计；失败只记录，不回滚计划（计划行本身已带 created_by）。"""
    try:
        with writer.cursor() as cur:
            cur.execute(
                "INSERT INTO ops_audit_event"
                " (incident_id, actor, action, before_state, after_state, detail, event_key)"
                " VALUES (%s, %s, %s, NULL, %s, CAST(%s AS JSON), %s)",
                (incident_id, actor, AUDIT_ACTION, "1",
                 json.dumps(detail, ensure_ascii=False, default=str), event_key))
        return True
    except pymysql.err.IntegrityError as exc:
        # 同 key 并发：另一条请求已先写审计；计划侧由 uk_ops_plan_active 兜底。
        LOGGER.warning("人工起草审计撞唯一键（event_key=%s）：%s", event_key, exc.args[0] if exc.args else "")
        return False
    except pymysql.MySQLError as exc:
        LOGGER.warning("人工起草审计写入失败（计划已落库，不回滚；event_key=%s）：%s",
                       event_key, type(exc).__name__)
        return False


def _result(plan: Mapping[str, Any], *, incident_no: str, replayed: bool,
            audit_written: bool) -> dict[str, Any]:
    return {
        "plan_id": int(plan["id"]),
        "incident_id": int(plan["incident_id"]),
        "incident_no": incident_no,
        "version": int(plan.get("version") or 0),
        "action": str(plan.get("action") or ""),
        "risk_level": int(plan.get("risk_level") or 0),
        "status": int(plan.get("status") or 0),
        "created_by": str(plan.get("created_by") or ""),
        "replayed": replayed,
        "audit_written": audit_written,
    }


def draft_manual_plan(reader: pymysql.connections.Connection,
                      writer: pymysql.connections.Connection, *,
                      incident_no: str, action: str, params: Mapping[str, Any] | None,
                      reason: str, actor: str, idempotency_key: str,
                      configured: str | None = None,
                      draft_writer=db_ops.draft_repair_plan) -> dict[str, Any]:
    """人工起草一条计划；成功返回计划视图，业务拒绝抛 `ManualPlanError`。"""
    incident_no = str(incident_no or "").strip()
    action = str(action or "").strip()
    actor = str(actor or "").strip() or "svc:admin-proxy"
    idempotency_key = str(idempotency_key or "").strip()
    reason = str(reason or "").strip()
    if not incident_no:
        raise ManualPlanError("INCIDENT_NO_REQUIRED", 400, "incidentNo 必填")
    if not idempotency_key:
        raise ManualPlanError("IDEMPOTENCY_KEY_REQUIRED", 400, "Idempotency-Key 必填")
    if len(idempotency_key) > 96:
        raise ManualPlanError("IDEMPOTENCY_KEY_TOO_LONG", 400, "Idempotency-Key 超过 96 字符")
    if not action:
        raise ManualPlanError("ACTION_REQUIRED", 400, "action 必填")
    if not reason:
        raise ManualPlanError("REASON_REQUIRED", 400, "reason 必填（审计需要）")
    if len(reason) > 500:
        raise ManualPlanError("REASON_TOO_LONG", 400, "reason 超过 500 字符")

    try:
        incident = _load_incident(reader, incident_no)
    except pymysql.MySQLError as exc:
        raise ManualPlanDbUnavailable(type(exc).__name__) from exc
    if incident is None:
        raise ManualPlanError("NO_SUCH_INCIDENT", 404, f"事件 {incident_no} 不存在")
    if int(incident.get("status") or 0) not in ACTIVE_INCIDENT_STATUSES:
        raise ManualPlanError("INCIDENT_NOT_ACTIVE", 409,
                              f"事件 {incident_no} 当前状态不允许起草计划")

    status_row = ops_actions.action_status(action, configured=configured)
    if status_row is None:
        raise ManualPlanError("ACTION_NOT_REGISTERED", 409, f"动作 {action} 未注册")
    if status_row.get("enabled") is not True:
        raise ManualPlanError("ACTION_NOT_ENABLED", 409, f"动作 {action} 未启用")
    if str(status_row.get("status") or "") == "readonly":
        raise ManualPlanError("ACTION_READONLY", 409, f"动作 {action} 是只读档，没有执行器")
    spec = ops_actions.draft_spec(action, configured=configured)
    if spec is None:
        raise ManualPlanError("ACTION_NOT_ENABLED", 409, f"动作 {action} 不在起草白名单")

    errors = validate_manual_params(action, params, configured=configured)
    if errors:
        raise ManualPlanError("PARAMS_INVALID", 400, "；".join(errors[:8]))

    event_key = AUDIT_EVENT_PREFIX + incident_no + ":" + idempotency_key
    try:
        existing = _find_audit(writer, event_key)
    except pymysql.MySQLError as exc:
        raise ManualPlanDbUnavailable(type(exc).__name__) from exc
    if existing:
        if str(existing.get("incident_no") or "") != incident_no \
                or str(existing.get("action") or "") != action:
            raise ManualPlanError("IDEMPOTENCY_KEY_REUSED", 409,
                                  "同一 Idempotency-Key 已用于不同事件或动作")
        plan_id = existing.get("plan_id")
        plan = _load_plan(writer, int(plan_id)) if plan_id is not None else None
        if plan is not None:
            return _result(plan, incident_no=incident_no, replayed=True, audit_written=True)
        raise ManualPlanError("IDEMPOTENCY_KEY_STALE", 409,
                              "该 Idempotency-Key 的旧计划已不可读，请换新键重试")

    created_by = ("manual:" + actor)[:32]
    try:
        plan_id = draft_writer(
            writer, incident_id=int(incident["id"]), action=action,
            preconditions=dict(spec["preconditions"]), params=dict(params or {}),
            risk_level=int(spec["risk_level"]), risk_hint="manual", reason=reason,
            created_by=created_by)
    except pymysql.MySQLError as exc:
        raise ManualPlanDbUnavailable(type(exc).__name__) from exc
    if plan_id is None:
        raise ManualPlanError("ACTIVE_PLAN_EXISTS", 409,
                              f"事件 {incident_no} 已有活动计划；旧版须先转终态")

    plan = _load_plan(writer, int(plan_id))
    if plan is None:
        raise ManualPlanError("PLAN_READ_FAILED", 500, "计划已写入但回读失败，请查审计")
    audit_written = _write_audit(
        writer, incident_id=int(incident["id"]), actor=actor,
        detail={"plan_id": int(plan_id), "incident_no": incident_no, "action": action,
                "idempotency_key": idempotency_key, "source": "manual"},
        event_key=event_key)
    return _result(plan, incident_no=incident_no, replayed=False,
                   audit_written=audit_written)
