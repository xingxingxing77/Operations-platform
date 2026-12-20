# -*- coding: utf-8 -*-
"""MallOps 诊断只读工具层。

- 每个工具是闭包注入的 async 函数：本模块不建 HTTP 客户端、不连库，
  `db_query` / `pay_query` / `order_timeline` / `runbook_search` / `evidence_sink` 全部由外部注入
  （测试 `test_no_adhoc_http_client` 会扫描 app/ 下直接创建客户端的写法）。
- 按域分权：`TOOL_WHITELIST` 是角色→工具名白名单的唯一来源；`build_domain_tools()`
  只装配白名单内的工具，越权工具在装配阶段就不出现。
- 工具输出统一信封、不抛异常：成功 `{"ok": True, "tool": ..., "data": ...}`，
  失败 `{"ok": False, "tool": ..., "reason": ...}`。
- 不可信输入边界：参数类型/范围校验 + 查询按 query_id 枚举（不接受裸 SQL）+ SQL 模板参数化；
  证据只在不抛异常的成功路径写入 `evidence_sink`（带 `domain`，供下游做越域检查）。
"""

from __future__ import annotations

import asyncio
import copy
import json
import math
import re
import time
from dataclasses import dataclass
from datetime import date, datetime, timezone
from decimal import Decimal
from typing import Any, Callable, Mapping

from app import data_paths, ops_state
from app.tools.faq_tools import has_evidence

#: db_readonly 单次返回行数上限（超出截断并在信封里标 truncated）
MAX_ROWS = 200

#: 只读查询可重试的 MySQL 错误码：连接类（2003 连不上 / 2006 服务端断开 / 2013 连接丢失 /
#: 1927 连接被杀 / 1040 连接数满 / 1053 服务关闭中）+ 并发类（1205 锁等待超时 / 1213 死锁）。
#: 只读 SELECT 重试无副作用；语法错/表不存在/权限不足这类确定性错误**不重试**（重发结果不变），
#: 与 HTTP 只读层"只重试传输类错误"同一条规则。
_TRANSIENT_DB_ERRNOS = frozenset({1040, 1053, 1205, 1213, 1927, 2003, 2006, 2013})
#: 重试与退避：最多再补一枪（总尝试 2 次），两次之间等 50ms。
_DB_MAX_ATTEMPTS = 2
_DB_RETRY_BACKOFF_SECONDS = 0.05
#: 工具总时限默认 5s（`DEFAULT_TOOL_TIMEOUT_SECONDS`）；首枪耗时超过 4s 就不再补枪，
#: 避免重试把「db-error」磨成「tool-timeout」、把真实原因磨没。
_DB_RETRY_ELAPSED_BUDGET_SECONDS = 4.0


def _db_error_errno(exc: BaseException) -> int | None:
    """从数据库异常里取错误码（pymysql 形：args[0] 是 errno）；取不到返回 None。"""
    args = getattr(exc, "args", ()) or ()
    first = args[0] if args else None
    return first if isinstance(first, int) and not isinstance(first, bool) else None


def _is_transient_db_error(exc: BaseException) -> bool:
    """只重试"临时性"数据库错误；确定性错误（SQL 写错、对象不存在、无权限）不重试。"""
    name = type(exc).__name__
    if name == "InterfaceError":       # 连接层错误（pymysql 在连接失效时抛这个）
        return True
    if isinstance(exc, (ConnectionResetError, ConnectionAbortedError, BrokenPipeError, TimeoutError)):
        return True
    return name == "OperationalError" and _db_error_errno(exc) in _TRANSIENT_DB_ERRNOS


async def _db_query_with_retry(db_query: Callable, sql: str, params: dict) -> tuple[list | None, int, BaseException | None]:
    """执行只读查询：临时错误最多补一枪。返回 `(rows, attempts, last_error)`。

    取消与费用预算异常原样上抛（⛔ 不重试）；确定性错误立即返回，不浪费第二次等待。
    """
    attempts = 0
    started = time.monotonic()
    last_error: BaseException | None = None
    while attempts < _DB_MAX_ATTEMPTS:
        attempts += 1
        try:
            return list(await asyncio.to_thread(db_query, sql, params) or []), attempts, None
        except (asyncio.CancelledError, ops_state.BudgetExhausted):
            raise
        except Exception as exc:  # noqa: BLE001 —— 分类后决定重试还是转失败信封
            last_error = exc
            if (not _is_transient_db_error(exc) or attempts >= _DB_MAX_ATTEMPTS
                    or time.monotonic() - started > _DB_RETRY_ELAPSED_BUDGET_SECONDS):
                return None, attempts, exc
            await asyncio.sleep(_DB_RETRY_BACKOFF_SECONDS)
    return None, attempts, last_error


@dataclass(frozen=True)
class QuerySpec:
    """一条只读查询模板（SQL 只落在只读账号被授权的表上）。"""

    query_id: str
    domain: str
    sql: str
    params: tuple[str, ...]


@dataclass(frozen=True)
class ObjectScope:
    """本次 run 允许访问的业务对象（由 incident 主对象与库内关系派生）。

    `source` 记录解析来源（`incident.order_id` / `oms_order.order_sn->id` / `object-ambiguous:*` /
    `scope-build-failed:*`），随证据 payload 落库，便于回看"为什么这个对象被允许"。
    """

    order_ids: frozenset[int] = frozenset()
    order_sns: frozenset[str] = frozenset()
    apply_ids: frozenset[int] = frozenset()
    sku_ids: frozenset[int] = frozenset()
    source: str = "none"

    def reason_for(self, params: Mapping[str, Any]) -> str | None:
        """参数对象越界时返回 reason；合法返回 None。`limit` 等非对象参数不参与。"""
        if "order_id" in params and int(params["order_id"]) not in self.order_ids:
            return "object-out-of-scope:order_id"
        if "apply_id" in params and int(params["apply_id"]) not in self.apply_ids:
            return "object-out-of-scope:apply_id"
        if "sku_id" in params and int(params["sku_id"]) not in self.sku_ids:
            return "object-out-of-scope:sku_id"
        if "order_sn" in params:
            if "object-ambiguous:order_sn" in self.source:
                return "object-ambiguous:order_sn"
            if (str(params["order_sn"]) not in self.order_sns
                    or len(self.order_ids) != 1 or len(self.order_sns) != 1):
                return "object-out-of-scope:order_sn"
        return None


def build_object_scope(incident: Mapping[str, Any], *, db_query: Callable[[str, dict], list]) -> ObjectScope:
    """从 incident 主对象 + 库内关系派生允许对象；解析不唯一/失败时按空集 fail-closed。"""
    order_ids: set[int] = set()
    order_sns: set[str] = set()
    apply_ids: set[int] = set()
    sku_ids: set[int] = set()
    sources: list[str] = []

    raw_order_id = incident.get("order_id")
    if isinstance(raw_order_id, int) and not isinstance(raw_order_id, bool) and raw_order_id > 0:
        order_ids.add(raw_order_id)
        sources.append("incident.order_id")
    raw_sn = incident.get("order_sn")
    if isinstance(raw_sn, str) and raw_sn.strip():
        sn = raw_sn.strip()
        try:
            rows = list(db_query("SELECT id FROM oms_order WHERE order_sn = %(order_sn)s LIMIT 2",
                                 {"order_sn": sn}) or [])
        except (asyncio.CancelledError, ops_state.BudgetExhausted):
            raise
        except Exception as exc:
            rows = []
            sources.append(f"scope-build-failed:{type(exc).__name__}")
        resolved = rows[0].get("id") if len(rows) == 1 and isinstance(rows[0], Mapping) else None
        if type(resolved) is int and resolved > 0:
            if order_ids and resolved not in order_ids:
                return ObjectScope(source="object-out-of-scope:order_sn")
            order_ids.add(resolved)
            order_sns.add(sn)
            sources.append("oms_order.order_sn->id")
        elif len(rows) > 1:
            sources.append("object-ambiguous:order_sn")
        elif not any(s.startswith("scope-build-failed") for s in sources):
            sources.append("object-not-found:order_sn")

    # C1/C4 的检测行主键就是 sku id（订单无关）；缺这一段时 C 调查员只能拿到空范围
    raw_sku = incident.get("sku_id")
    if isinstance(raw_sku, int) and not isinstance(raw_sku, bool) and raw_sku > 0:
        sku_ids.add(raw_sku)
        sources.append("incident.sku_id")

    for order_id in sorted(order_ids):
        try:
            applies = list(db_query(
                "SELECT id FROM oms_order_return_apply WHERE order_id = %(order_id)s",
                {"order_id": order_id}) or [])
            apply_ids.update(int(r["id"]) for r in applies if isinstance(r.get("id"), int))
            items = list(db_query(
                "SELECT product_sku_id FROM oms_order_item WHERE order_id = %(order_id)s",
                {"order_id": order_id}) or [])
            sku_ids.update(int(r["product_sku_id"]) for r in items
                           if isinstance(r.get("product_sku_id"), int))
        except (asyncio.CancelledError, ops_state.BudgetExhausted):
            raise
        except Exception as exc:
            sources.append(f"scope-build-failed:{type(exc).__name__}")

    return ObjectScope(order_ids=frozenset(order_ids), order_sns=frozenset(order_sns),
                       apply_ids=frozenset(apply_ids), sku_ids=frozenset(sku_ids),
                       source=";".join(sources) or "none")


def _object_ref_for(params: Mapping[str, Any], scope: ObjectScope | None = None) -> dict | None:
    if "order_id" in params:
        return {"type": "order", "id": int(params["order_id"])}
    if "apply_id" in params:
        return {"type": "return_apply", "id": int(params["apply_id"])}
    if "sku_id" in params:
        return {"type": "sku", "id": int(params["sku_id"])}
    if "order_sn" in params and scope and len(scope.order_ids) == len(scope.order_sns) == 1:
        if params["order_sn"] in scope.order_sns:
            return {"type": "order", "id": next(iter(scope.order_ids))}
    return None


#: 调查查询目录（按 query_id 枚举，不接受裸 SQL；与 ops_rules 保持同一套白名单模板约束）
QUERY_CATALOG: tuple[QuerySpec, ...] = (
    QuerySpec(
        "order_snapshot", "A",
        "SELECT id, order_sn, status, pay_type, total_amount, pay_amount, payment_time,"
        " confirm_status, receive_time, delete_status, create_time"
        " FROM oms_order WHERE id = %(order_id)s",
        ("order_id",)),
    QuerySpec(
        "order_history", "A",
        "SELECT id, order_id, operate_man, create_time, order_status, note"
        " FROM oms_order_operate_history WHERE order_id = %(order_id)s"
        " ORDER BY id ASC LIMIT %(limit)s",
        ("order_id", "limit")),
    QuerySpec(
        "payment_facts", "B",
        "SELECT id, order_sn, status, pay_type, pay_amount, total_amount, payment_time"
        " FROM oms_order WHERE id = %(order_id)s",
        ("order_id",)),
    QuerySpec(
        "refund_state", "B",
        "SELECT id, order_id, order_sn, status, refund_status, refund_trade_no, return_amount"
        " FROM oms_order_return_apply WHERE id = %(apply_id)s",
        ("apply_id",)),
    QuerySpec(
        "stock_snapshot", "C",
        "SELECT id, sku_code, product_id, stock, lock_stock"
        " FROM pms_sku_stock WHERE id = %(sku_id)s",
        ("sku_id",)),
    QuerySpec(
        "order_stock_items", "C",
        "SELECT id, order_id, product_id, product_sku_id, product_sku_code, product_quantity"
        " FROM oms_order_item WHERE order_id = %(order_id)s ORDER BY id ASC LIMIT %(limit)s",
        ("order_id", "limit")),
    QuerySpec(
        "return_apply_state", "D",
        "SELECT id, order_id, order_sn, status, refund_status, refund_trade_no, return_amount,"
        " handle_time, create_time"
        " FROM oms_order_return_apply WHERE id = %(apply_id)s",
        ("apply_id",)),
    QuerySpec(
        "coupon_state", "D",
        "SELECT id, coupon_id, member_id, order_id, order_sn, use_status, use_time, create_time"
        " FROM sms_coupon_history WHERE order_id = %(order_id)s ORDER BY id ASC LIMIT %(limit)s",
        ("order_id", "limit")),
    QuerySpec(
        "points_snapshot", "D",
        "SELECT m.id, m.integration, m.history_integration, m.growth, m.history_growth"
        " FROM ums_member m JOIN oms_order o ON o.member_id = m.id WHERE o.id = %(order_id)s",
        ("order_id",)),
    QuerySpec(
        "points_history", "D",
        "SELECT h.id, h.member_id, h.create_time, h.change_type, h.change_count,"
        " h.source_type, h.operate_man, h.operate_note"
        " FROM ums_integration_change_history h"
        " JOIN oms_order o ON o.member_id = h.member_id"
        " WHERE o.id = %(order_id)s ORDER BY h.id ASC LIMIT %(limit)s",
        ("order_id", "limit")),
    QuerySpec(
        "es_sync_fail_list", "E",
        "SELECT id, product_id, fail_reason, attempted_action, attempts, last_error, status, create_time"
        " FROM pms_es_sync_fail_log WHERE status = 'PENDING' ORDER BY id ASC LIMIT %(limit)s",
        ("limit",)),
    QuerySpec(
        "comment_ai_fail_list", "E",
        "SELECT id, comment_id, product_id, fail_reason, attempted_action, attempts, last_error,"
        " status, create_time FROM pms_comment_ai_fail_log WHERE status = 'PENDING'"
        " ORDER BY id ASC LIMIT %(limit)s",
        ("limit",)),
)

QUERY_CATALOG_BY_ID: dict[str, QuerySpec] = {spec.query_id: spec for spec in QUERY_CATALOG}

MAX_FACTS = 40
MAX_FACT_STRING = 512
MAX_FACT_BYTES = 16 * 1024
_FACT_FIELDS = {
    "order_snapshot": "id order_sn status pay_type total_amount pay_amount payment_time confirm_status receive_time delete_status create_time",
    "order_history": "id order_id create_time order_status",
    "payment_facts": "id order_sn status pay_type pay_amount total_amount payment_time",
    "refund_state": "id order_id order_sn status refund_status refund_trade_no return_amount",
    "stock_snapshot": "id sku_code product_id stock lock_stock",
    "order_stock_items": "id order_id product_id product_sku_id product_sku_code product_quantity",
    "return_apply_state": "id order_id order_sn status refund_status refund_trade_no return_amount handle_time create_time",
    "coupon_state": "id coupon_id member_id order_id order_sn use_status use_time create_time",
    "points_snapshot": "id integration history_integration growth history_growth",
    "points_history": "id member_id create_time change_type change_count source_type operate_man operate_note",
    "es_sync_fail_list": "id product_id attempted_action attempts status create_time",
    "comment_ai_fail_list": "id comment_id product_id attempted_action attempts status create_time",
    "active_pay_query": "id order_id order_sn trade_status amount currency channel queried_at",
    "trade_events": "id order_id order_sn event_type source occurred_at create_time outcome error_code",
    "event_payload": "stage pay_type item_count trade_status total_amount outcome error_code",
}
_PRIMARY_PARAMS = {"order_snapshot": "order_id", "payment_facts": "order_id",
                   "refund_state": "apply_id", "return_apply_state": "apply_id",
                   "stock_snapshot": "sku_id", "active_pay_query": "order_id"}
_REQUIRED_FIELDS = frozenset("id order_id order_sn status order_status trade_status event_type".split())


def _failure(tool: str, reason: str, *, object_ref=None, source_ref=None, attempts: int = 1) -> dict:
    """失败信封；`attempts` 是上游传输的真实尝试次数（有上游信封时透传，缺省 1）。"""
    return {"ok": False, "tool": tool, "data": None, "object_ref": object_ref,
            "source_ref": source_ref, "observed_at": datetime.now(timezone.utc).isoformat(),
            "facts": None, "truncated": False, "evidence_id": None, "reason": reason,
            "attempts": int(attempts or 1)}


def _upstream_reason(result: Mapping, fallback: str) -> str:
    reason = result.get("reason")
    return reason if isinstance(reason, str) and re.fullmatch(r"[A-Za-z0-9_.:-]{1,128}", reason) else fallback


def _check_binding(row: Mapping, params: Mapping, scope: ObjectScope | None,
                   primary: str | None = None) -> None:
    order_id = params.get("order_id")
    if order_id is None and scope and len(scope.order_ids) == 1:
        order_id = next(iter(scope.order_ids))
    if "id" in row and primary:
        expected = order_id if primary == "order_id" else params.get(primary)
        if expected is None or type(row["id"]) is not int or row["id"] != expected:
            raise ValueError("object-out-of-scope:returned-id")
    if row.get("order_id") is not None:
        if order_id is None or type(row["order_id"]) is not int or row["order_id"] != order_id:
            raise ValueError("object-out-of-scope:returned-order_id")
    if row.get("order_sn") is not None:
        expected_sn = params.get("order_sn")
        if expected_sn is None and scope and len(scope.order_sns) == len(scope.order_ids) == 1:
            if order_id in scope.order_ids:
                expected_sn = next(iter(scope.order_sns))
        if expected_sn is None or row["order_sn"] != expected_sn:
            raise ValueError("object-out-of-scope:returned-order_sn")


def _project(row: Mapping, kind: str, cuts: set[str]) -> dict:
    if not isinstance(row, Mapping):
        raise ValueError("facts-bad-shape")
    fact = {}
    for key in _FACT_FIELDS[kind].split():
        if key not in row:
            continue
        value = row[key]
        if isinstance(value, (datetime, date)):
            value = value.isoformat()
        elif isinstance(value, Decimal):
            value = str(value) if value.is_finite() else None
        if not (value is None or isinstance(value, (str, int, float, bool))):
            raise ValueError("facts-bad-shape")
        if isinstance(value, float) and not math.isfinite(value):
            raise ValueError("facts-bad-shape")
        if isinstance(value, str) and len(value) > MAX_FACT_STRING:
            if key in _REQUIRED_FIELDS or key.endswith(("_time", "_at")):
                raise ValueError("facts-required-field-too-long")
            value = value[:MAX_FACT_STRING]
            cuts.add("strings")
        fact[key] = value
    if kind == "trade_events":
        fact.setdefault("occurred_at", row.get("create_time") and fact.get("create_time"))
        if isinstance(row.get("payload"), Mapping):
            fact["payload"] = _project(row["payload"], "event_payload", cuts)
    return fact


def _project_rows(rows, kind: str, params: Mapping, scope: ObjectScope | None,
                  cuts: set[str]) -> list[dict]:
    if not isinstance(rows, list):
        raise ValueError("facts-bad-shape")
    facts = []
    for row in rows:
        if not isinstance(row, Mapping):
            raise ValueError("facts-bad-shape")
        _check_binding(row, params, scope, _PRIMARY_PARAMS.get(kind))
        if kind == "trade_events" and isinstance(row.get("payload"), Mapping):
            _check_binding(row["payload"], params, scope)
        if len(facts) < MAX_FACTS:
            facts.append(_project(row, kind, cuts))
    if len(rows) > MAX_FACTS:
        cuts.add("rows")
    return facts


def _bound_facts(facts, cuts: set[str]) -> None:
    rows = facts if isinstance(facts, list) else facts.get("history")
    if isinstance(rows, list) and isinstance(facts, dict) and len(facts) > 1 and len(rows) == MAX_FACTS:
        rows.pop()
        cuts.add("rows")
    while len(json.dumps(facts, ensure_ascii=True, allow_nan=False).encode("utf-8")) > MAX_FACT_BYTES:
        if not isinstance(rows, list) or not rows:
            raise ValueError("facts-too-large")
        rows.pop()
        cuts.add("bytes")
    if "bytes" in cuts and not rows:
        raise ValueError("facts-too-large")


_TOOL_HUMAN_NAMES: dict[str, str] = {
    "db_readonly:order_snapshot": "订单快照",
    "db_readonly:order_history": "订单操作历史",
    "db_readonly:payment_facts": "支付事实",
    "db_readonly:stock_snapshot": "库存快照",
    "db_readonly:goods_snapshot": "商品快照",
    "db_readonly:after_sale_snapshot": "售后单快照",
    "active_pay_query": "支付渠道查单",
}


def _tool_human_name(tool: str) -> str:
    """工具名 → 人话名；未知工具保留原名，不编造业务含义。"""
    return _TOOL_HUMAN_NAMES.get(tool, tool)


async def _record_facts(tool, params, scope, facts, cuts, stats, domain, source_type,
                        reference_id, evidence_sink, *, attempts: int = 1) -> dict:
    """`attempts`：上游传输的真实尝试次数（HTTP 只读重试=2；DB 工具默认 1），进 L5c 调用轨迹。"""
    try:
        _bound_facts(facts, cuts)
    except ValueError as exc:
        return _failure(tool, str(exc))
    observed_at = datetime.now(timezone.utc).isoformat()
    rows = facts if isinstance(facts, list) else [facts, *facts.get("history", [])]
    record_ids = [r["id"] for r in rows if r.get("id") is not None]
    source_ref = {"kind": "db" if source_type == 1 else "http",
                  "query_id": tool.split(":", 1)[-1], "record_ids": record_ids,
                  "as_of": observed_at}
    out = {"ok": True, "tool": tool, "object_ref": _object_ref_for(params, scope),
           "source_ref": source_ref, "observed_at": observed_at, "facts": facts,
           "attempts": int(attempts or 1),
           "truncated": bool(cuts), "truncation": sorted(cuts), "evidence_id": None, "reason": None}
    if evidence_sink is not None:
        payload = {**stats, **{k: v for k, v in out.items() if k not in ("ok", "tool")},
                   "summary": f"{_tool_human_name(tool)}：{len(rows)} 条读数",
                   "scope_source": scope.source if scope else None}
        record = {"domain": domain, "source_type": source_type, "reference_id": reference_id,
                  "payload": copy.deepcopy(payload)}
        try:
            evidence_id = await asyncio.to_thread(evidence_sink, record)
        except (asyncio.CancelledError, ops_state.BudgetExhausted):
            raise
        except Exception:
            return _failure(tool, "evidence-write-failed", object_ref=out["object_ref"], source_ref=source_ref)
        if type(evidence_id) is not int or evidence_id <= 0:
            return _failure(tool, "evidence-write-failed", object_ref=out["object_ref"], source_ref=source_ref)
        out["evidence_id"] = evidence_id
    out["data"] = copy.deepcopy(facts)
    return out

def _redis_stock_mismatch_tool(redis_query, evidence_sink,
                               scope: ObjectScope | None = None) -> Callable:
    """构造 `redis_stock_mismatch(seckill_goods_id)`：秒杀 Redis 计数与 DB 行对账（只读）。"""
    tool_name = "redis_stock_mismatch"

    async def call(params: Mapping[str, Any]) -> dict:
        if not isinstance(params, Mapping) or set(params) != {"seckill_goods_id"}:
            return _failure(tool_name, "invalid-params:keys")
        sid = _positive_int(params.get("seckill_goods_id"))
        if sid is None:
            return _failure(tool_name, "invalid-params:value:seckill_goods_id")
        if redis_query is None:
            return _failure(tool_name, "redis-not-configured")
        query_params = {"seckill_goods_id": sid}
        try:
            rows = list(await redis_query(dict(query_params)) or [])
        except (asyncio.CancelledError, ops_state.BudgetExhausted):
            raise
        except Exception as exc:
            return _failure(tool_name, f"redis-error:{type(exc).__name__}")
        facts = []
        for row in rows[:MAX_FACTS]:
            if not isinstance(row, Mapping):
                return _failure(tool_name, "facts-bad-shape")
            facts.append({key: row.get(key) for key in
                          ("id", "seckill_goods_id", "redis_stock", "db_stock") if key in row})
        return await _record_facts(tool_name, query_params, scope, facts, set(),
                                   {"params": query_params, "row_count": min(len(rows), MAX_ROWS)},
                                   "C", 1, tool_name, evidence_sink)

    return call


#: 非 db_readonly 工具的参数名（与各工具内联校验的键集保持一致；是渲染给模型看的参数清单的唯一来源）
_NON_DB_TOOL_PARAMS: dict[str, tuple[str, ...]] = {
    "active_pay_query": ("order_sn",),
    "order_timeline": ("order_id",),
    "trade_events": ("order_id",),
    "search_runbook": ("query",),
    "redis_stock_mismatch": ("seckill_goods_id",),
}


#: 非 db 工具的 JSON Schema 值类型（limit 单独按 MAX_ROWS 封顶）
_TOOL_PARAM_TYPES: dict[str, dict[str, str]] = {
    "active_pay_query": {"order_sn": "string"},
    "order_timeline": {"order_id": "integer"},
    "trade_events": {"order_id": "integer"},
    "search_runbook": {"query": "string"},
    "redis_stock_mismatch": {"seckill_goods_id": "integer"},
}


def tool_schema(name: str) -> dict:
    """工具参数的 JSON Schema（与 `tool_param_names` / `_validate_params` 同一键集）。"""
    params = tool_param_names(name)
    spec_types = _TOOL_PARAM_TYPES.get(name, {})
    properties: dict[str, dict] = {}
    for param in params:
        if param == "limit":
            properties[param] = {"type": "integer", "minimum": 1, "maximum": MAX_ROWS}
        else:
            properties[param] = {"type": spec_types.get(param, "integer"), "minimum": 1}
    return {"type": "object", "properties": properties,
            "required": list(params), "additionalProperties": False}


def tool_param_names(name: str) -> tuple[str, ...]:
    """返回工具要求的参数名（精确键集；渲染进模型话术的唯一来源，与各工具校验器同源）。

    此前话术只渲染工具名，而校验要求键集精确相等，真实模型因为不知道要带 `limit` 等键，
    6 次工具调用全部被拒，诊断拿不到任何证据。本函数供 `ops_investigators._render_tool_catalog` 调用。
    """
    if name.startswith("db_readonly:"):
        spec = QUERY_CATALOG_BY_ID.get(name.split(":", 1)[1])
        return spec.params if spec is not None else ()
    return _NON_DB_TOOL_PARAMS.get(name, ())

#: 角色→工具名白名单（唯一来源）：调查域 A~E 按域挂工具，analyst/planner 两个角色只挂手册检索
TOOL_WHITELIST: dict[str, frozenset[str]] = {
    "A": frozenset({"db_readonly:order_snapshot", "db_readonly:order_history", "order_timeline"}),
    "B": frozenset({"db_readonly:payment_facts", "db_readonly:refund_state", "active_pay_query"}),
    "C": frozenset({"db_readonly:stock_snapshot", "db_readonly:order_stock_items",
                    "redis_stock_mismatch"}),
    "D": frozenset({"db_readonly:return_apply_state", "db_readonly:coupon_state",
                    "db_readonly:points_snapshot", "db_readonly:points_history",
                    # 退款差异要读订单商品/金额；C 域不派 ⇒ 售后域自己持该只读查询
                    "db_readonly:order_stock_items"}),
    "E": frozenset({"db_readonly:order_history", "db_readonly:es_sync_fail_list",
                    "db_readonly:comment_ai_fail_list", "trade_events"}),
    "analyst": frozenset({"search_runbook"}),
    "planner": frozenset({"search_runbook"}),
}


#: 工具 → 依赖键（L5b 同 run 依赖短路与 L5c 调用轨迹的 `dependency` 字段共用此表）；
#: db_readonly:* 统一记 "db"，HTTP 类按依赖面分键，检索记 "es"
_TOOL_DEPENDENCY_BY_NAME: dict[str, str] = {
    "active_pay_query": "portal-payments",
    "order_timeline": "portal-timeline",
    "trade_events": "portal-trade-events",
    "search_runbook": "es",
}


def _dependency_of(tool_name: str) -> str:
    return "db" if tool_name.startswith("db_readonly:") else _TOOL_DEPENDENCY_BY_NAME.get(tool_name, "unknown")


def _stamp_trace_fields(envelope: dict, tool_name: str) -> dict:
    """给工具信封补轨迹字段：`dependency`（依赖键）、`attempts`（工具执行次数）、
    `source_group` / `source_wired`（A-P4：设计来源与生产是否接线，读面能直接看到事实来源）。

    `attempts` 默认 1；传输层（HTTP 只读重试）上报的真实尝试次数优先（setdefault 不覆盖）。
    只加字段不改已有键：任何测试对信封既有键的断言不受影响。
    """
    if isinstance(envelope, dict):
        envelope.setdefault("attempts", 1)
        envelope["dependency"] = _dependency_of(tool_name)
        source = data_paths.source_of_tool(tool_name)
        envelope.setdefault("source_group", source.group)
        envelope.setdefault("source_wired", source.wired)
    return envelope


def build_domain_tools(role: str, *, db_query: Callable[[str, dict], list] | None = None,
                       pay_query: Callable | None = None,
                       order_timeline: Callable | None = None,
                       trade_events: Callable | None = None,
                       runbook_search: Any | None = None,
                       redis_query: Callable | None = None,
                       evidence_sink: Callable[[dict], None] | None = None,
                       scope: ObjectScope | None = None) -> dict[str, Callable]:
    """按角色装配白名单内的工具（越权工具在装配阶段就不出现，这是分权的落点）；未知角色抛 ValueError。"""
    names = TOOL_WHITELIST.get(role)
    if names is None:
        raise ValueError(f"未知角色/域：{role}（白名单只有 A~E 与 analyst/planner）")
    tools: dict[str, Callable] = {}
    for name in sorted(names):
        if name.startswith("db_readonly:"):
            tools[name] = _db_readonly_tool(name.split(":", 1)[1], role, db_query,
                                            evidence_sink, scope)
        elif name == "active_pay_query":
            tools[name] = _pay_query_tool(pay_query, evidence_sink, scope)
        elif name == "order_timeline":
            tools[name] = _timeline_tool(order_timeline, evidence_sink, scope)
        elif name == "trade_events":
            tools[name] = _trade_events_tool(trade_events, evidence_sink, scope)
        elif name == "redis_stock_mismatch":
            tools[name] = _redis_stock_mismatch_tool(redis_query, evidence_sink, scope)
        elif name == "search_runbook":
            tools[name] = _runbook_tool(runbook_search)
    # 统一在装配出口盖轨迹字段：dependency / attempts（内层各工具保持只管自己的信封语义）
    return {name: _stamp_wrap(call, name) for name, call in tools.items()}


def _stamp_wrap(call: Callable, tool_name: str) -> Callable:
    """把 `_stamp_trace_fields` 包在工具闭包外层（保持原闭包签名与异常语义）。"""

    async def stamped(params):
        return _stamp_trace_fields(await call(params), tool_name)

    return stamped


#: 单个工具调用的默认墙钟上限；超时转失败信封（调查员按失败事实继续，不整单崩）
DEFAULT_TOOL_TIMEOUT_SECONDS = 5.0


def guard_tools(tools: Mapping[str, Callable], *,
                cache: dict | None = None,
                timeout_seconds: float = DEFAULT_TOOL_TIMEOUT_SECONDS) -> dict[str, Callable]:
    """给一组工具加执行期护栏：同 run 同参数结果缓存 + 单次调用超时失败信封。

    - 缓存键 = (工具名, params 规范化 JSON)；命中直接返回**同一个信封**（证据 id 一致，账本侧去重）；
    - 超时不抛异常，改回 `ok=False,error=tool-timeout`（调查员会把它当失败事实，不中断其它域）；
    - 只包装配出口，工具内部校验/证据写入语义不变。
    """
    guarded: dict[str, Callable] = {}
    for name, call in tools.items():
        async def run(params, _name=name, _call=call):
            key = None
            if cache is not None:
                try:
                    key = (_name, json.dumps(params, sort_keys=True, default=str))
                except (TypeError, ValueError):
                    key = None
                if key is not None and key in cache:
                    return cache[key]
            try:
                result = await asyncio.wait_for(_call(params), timeout=max(0.01, float(timeout_seconds)))
            except asyncio.TimeoutError:
                result = _stamp_trace_fields(
                    {"ok": False, "tool": _name, "error": "tool-timeout"}, _name)
            if key is not None:
                cache[key] = result
            return result
        guarded[name] = run
    return guarded


def _positive_int(value: Any) -> int | None:
    """正整数参数归一：接受 int 或纯数字字符串（真模型常把 30502 输出成 "30502"）。"""
    if isinstance(value, str) and value.strip().isdigit():
        value = int(value.strip())
    if isinstance(value, int) and not isinstance(value, bool) and value > 0:
        return value
    return None


def _validate_params(spec: QuerySpec, params: Mapping[str, Any]) -> tuple[dict, str | None]:
    """参数白名单校验：键集合精确相等 + 正整数（bool 不算）+ limit ≤ MAX_ROWS。"""
    if not isinstance(params, Mapping):
        return {}, "invalid-params:not-a-mapping"
    given = dict(params)
    missing = [p for p in spec.params if p not in given]
    extra = [k for k in given if k not in spec.params]
    if missing or extra:
        return {}, f"invalid-params:keys:{','.join(missing + extra)}"
    for key, value in given.items():
        coerced = _positive_int(value)
        if coerced is None:
            return {}, f"invalid-params:value:{key}"
        given[key] = coerced
        if key == "limit" and coerced > MAX_ROWS:
            return {}, "invalid-params:value:limit"
    return given, None


def _db_readonly_tool(query_id: str, role: str, db_query, evidence_sink,
                      scope: ObjectScope | None = None) -> Callable:
    """构造某条 db_readonly 查询的闭包：参数/对象范围校验 → 注入执行（线程池）→ 行截断 → 成功才写证据。"""
    spec = QUERY_CATALOG_BY_ID[query_id]
    tool_name = f"db_readonly:{query_id}"

    async def call(params: Mapping[str, Any]) -> dict:
        validated, error = _validate_params(spec, params)
        if error:
            return _failure(tool_name, error)
        if scope is not None:
            reason = scope.reason_for(validated)
            if reason:
                return _failure(tool_name, reason)
        if db_query is None:
            return _failure(tool_name, "db-not-configured")
        rows, attempts, db_error = await _db_query_with_retry(db_query, spec.sql, dict(validated))
        if db_error is not None:
            return _failure(tool_name, f"db-error:{type(db_error).__name__}", attempts=attempts)
        cuts: set[str] = set()
        try:
            facts = _project_rows(rows, query_id, validated, scope, cuts)
        except ValueError as exc:
            return _failure(tool_name, str(exc), attempts=attempts)
        return await _record_facts(tool_name, validated, scope, facts, cuts,
                                   {"params": validated, "row_count": min(len(rows), MAX_ROWS)},
                                   role, 1, query_id, evidence_sink, attempts=attempts)

    return call


def _pay_query_tool(pay_query, evidence_sink, scope: ObjectScope | None = None) -> Callable:
    """构造 `active_pay_query(order_sn)`：支付通道实时查单，白名单只挂给支付域 B。"""

    async def call(params: Mapping[str, Any]) -> dict:
        tool_name = "active_pay_query"
        order_sn = params.get("order_sn") if isinstance(params, Mapping) else None
        if (not isinstance(order_sn, str) or not order_sn.strip()
                or len(order_sn.strip()) > MAX_FACT_STRING):
            return _failure(tool_name, "invalid-params:order_sn")
        if set(params) != {"order_sn"}:
            return _failure(tool_name, "invalid-params:keys")
        validated = {"order_sn": order_sn.strip()}
        if scope is not None:
            reason = scope.reason_for(validated)
            if reason:
                return _failure(tool_name, reason)
        if pay_query is None:
            return _failure(tool_name, "channel-not-configured")
        try:
            result = await pay_query(validated["order_sn"])
        except (asyncio.CancelledError, ops_state.BudgetExhausted):
            raise
        except Exception as exc:
            return _failure(tool_name, f"channel-error:{type(exc).__name__}")
        if not isinstance(result, Mapping):
            return _failure(tool_name, "channel-bad-shape")
        if result.get("ok") is not True:
            return _failure(tool_name, _upstream_reason(result, "channel-rejected"),
                            attempts=int(result.get("attempts") or 1))
        cuts: set[str] = set()
        data = result.get("data")
        if not isinstance(data, Mapping):
            return _failure(tool_name, "channel-bad-shape")
        try:
            _check_binding(result, validated, scope, "order_id")
            _check_binding(data, validated, scope, "order_id")
            facts = _project(data, tool_name, cuts)
        except ValueError as exc:
            return _failure(tool_name, str(exc))
        if not facts:
            return _failure(tool_name, "no-evidence")
        return await _record_facts(tool_name, validated, scope, facts, cuts,
                                   {"trade_status": facts.get("trade_status"), "amount": facts.get("amount")},
                                   "B", 2, validated["order_sn"], evidence_sink,
                                   attempts=int(result.get("attempts") or 1))

    return call


def _timeline_tool(order_timeline, evidence_sink, scope: ObjectScope | None = None) -> Callable:
    """构造 `order_timeline(order_id)`：订单操作时间线，白名单只挂给订单域 A。"""

    async def call(params: Mapping[str, Any]) -> dict:
        tool_name = "order_timeline"
        order_id = params.get("order_id") if isinstance(params, Mapping) else None
        if not isinstance(order_id, int) or isinstance(order_id, bool) or order_id < 1:
            return {"ok": False, "tool": tool_name, "reason": "invalid-params:order_id"}
        if scope is not None:
            reason = scope.reason_for({"order_id": order_id})
            if reason:
                return {"ok": False, "tool": tool_name, "reason": reason}
        if order_timeline is None:
            return {"ok": False, "tool": tool_name, "reason": "portal-not-configured"}
        try:
            result = await order_timeline(order_id)
        except Exception as exc:
            return {"ok": False, "tool": tool_name, "reason": f"read-error:{type(exc).__name__}"}
        if not isinstance(result, Mapping):
            return {"ok": False, "tool": tool_name, "reason": "portal-bad-shape"}
        out = dict(result)
        if result.get("ok") and evidence_sink is not None:
            data = result.get("data") or {}
            record = {"domain": "A", "source_type": 2, "reference_id": f"order:{order_id}",
                      "payload": {"summary": f"订单 {order_id} 的链路时间线：{len(data.get('history') or [])} 个阶段",
                                  "history": len(data.get("history") or []),
                                  "object_ref": {"type": "order", "id": order_id},
                                  "scope_source": scope.source if scope else None}}
            out["evidence_id"] = await asyncio.to_thread(evidence_sink, record)
        return out

    return call


def _trade_events_tool(trade_events, evidence_sink, scope: ObjectScope | None = None) -> Callable:
    """构造 `trade_events(order_id)`：读订单交易事件，走 portal 的 `GET /internal/ops/trade-events`。

    它是"回调到达但被拒"这类问题从 unknown 变成实据的证据来源之一：
    事件里有没有 `pay.callback.rejected`、拒因是 `sign` 还是 `verdict`，一次 HTTP 读取就能拿到。
    只读——这条工具不改订单、不补事件、也不把"读不到"美化成"没有回调"。
    """

    async def call(params: Mapping[str, Any]) -> dict:
        tool_name = "trade_events"
        # 键集要求精确相等：话术已告诉模型只收 order_id，多给的 limit/apply_id 若被静默吞掉，
        # 等于让模型以为参数生效了。
        if not isinstance(params, Mapping) or set(params) != {"order_id"}:
            missing = [p for p in ("order_id",) if p not in (params or {})]
            extra = [k for k in (params or {}) if k not in ("order_id",)]
            return {"ok": False, "tool": tool_name,
                    "reason": f"invalid-params:keys:{','.join(missing + extra)}" if isinstance(params, Mapping)
                              else "invalid-params:not-a-mapping"}
        order_id = params["order_id"]
        if not isinstance(order_id, int) or isinstance(order_id, bool) or order_id < 1:
            return {"ok": False, "tool": tool_name, "reason": "invalid-params:value:order_id"}
        if scope is not None:
            reason = scope.reason_for({"order_id": order_id})
            if reason:
                return {"ok": False, "tool": tool_name, "reason": reason}
        if trade_events is None:
            return {"ok": False, "tool": tool_name, "reason": "portal-not-configured"}
        try:
            result = await trade_events(order_id)
        except Exception as exc:
            return {"ok": False, "tool": tool_name, "reason": f"read-error:{type(exc).__name__}"}
        if not isinstance(result, Mapping):
            return {"ok": False, "tool": tool_name, "reason": "portal-bad-shape"}
        out = dict(result)
        if result.get("ok") and evidence_sink is not None:
            rows = result.get("data") or []
            record = {"domain": "E", "source_type": 2, "reference_id": f"trade-events:{order_id}",
                      "payload": {"summary": f"订单 {order_id} 的交易事件：{len(rows)} 条",
                                  "event_count": len(rows),
                                  "event_types": sorted({str(r.get("event_type"))
                                                         for r in rows if isinstance(r, Mapping)}),
                                  "object_ref": {"type": "order", "id": order_id},
                                  "scope_source": scope.source if scope else None}}
            out["evidence_id"] = await asyncio.to_thread(evidence_sink, record)
        return out

    return call


def _runbook_tool(runbook_search) -> Callable:
    """构造 `search_runbook(query)`：手册检索，提供背景知识，不当实时状态源；词面证据检查复用 faq 的 `has_evidence` 规则。"""

    async def call(params: Mapping[str, Any]) -> dict:
        tool_name = "search_runbook"
        query = params.get("query") if isinstance(params, Mapping) else None
        if not isinstance(query, str) or not query.strip():
            return {"ok": False, "tool": tool_name, "reason": "invalid-params:query"}
        if runbook_search is None:
            return {"ok": False, "tool": tool_name, "reason": "search-not-configured"}
        try:
            hits = await runbook_search.search_texts(query.strip(), "ai_ops_runbook", top_k=3)
        except Exception as exc:
            return {"ok": False, "tool": tool_name, "reason": f"search-unavailable:{type(exc).__name__}"}
        for hit in hits or []:
            text = str(hit.get("text", ""))
            if has_evidence(query.strip(), text):
                return {"ok": True, "tool": tool_name,
                        "data": {"text": text, "runbook_id": hit.get("id"), "source": "runbook"}}
        return {"ok": False, "tool": tool_name, "reason": "no-evidence"}

    return call
