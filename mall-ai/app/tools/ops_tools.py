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

from dataclasses import dataclass
from typing import Any, Callable, Mapping

from app.tools.faq_tools import has_evidence

#: db_readonly 单次返回行数上限（超出截断并在信封里标 truncated）
MAX_ROWS = 200


@dataclass(frozen=True)
class QuerySpec:
    """一条只读查询模板（SQL 只落在只读账号被授权的表上）。"""

    query_id: str
    domain: str
    sql: str
    params: tuple[str, ...]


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
        "SELECT id, order_id, order_sn, status, refund_status, refund_trade_no, handle_time, create_time"
        " FROM oms_order_return_apply WHERE id = %(apply_id)s",
        ("apply_id",)),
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

#: 非 db_readonly 工具的参数名（与各工具内联校验的键集保持一致；是渲染给模型看的参数清单的唯一来源）
_NON_DB_TOOL_PARAMS: dict[str, tuple[str, ...]] = {
    "active_pay_query": ("order_sn",),
    "order_timeline": ("order_id",),
    "trade_events": ("order_id",),
    "search_runbook": ("query",),
}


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
    "C": frozenset({"db_readonly:stock_snapshot", "db_readonly:order_stock_items"}),
    "D": frozenset({"db_readonly:return_apply_state"}),
    "E": frozenset({"db_readonly:order_history", "db_readonly:es_sync_fail_list",
                    "db_readonly:comment_ai_fail_list", "trade_events"}),
    "analyst": frozenset({"search_runbook"}),
    "planner": frozenset({"search_runbook"}),
}


def build_domain_tools(role: str, *, db_query: Callable[[str, dict], list] | None = None,
                       pay_query: Callable | None = None,
                       order_timeline: Callable | None = None,
                       trade_events: Callable | None = None,
                       runbook_search: Any | None = None,
                       evidence_sink: Callable[[dict], None] | None = None) -> dict[str, Callable]:
    """按角色装配白名单内的工具（越权工具在装配阶段就不出现，这是分权的落点）；未知角色抛 ValueError。"""
    names = TOOL_WHITELIST.get(role)
    if names is None:
        raise ValueError(f"未知角色/域：{role}（白名单只有 A~E 与 analyst/planner）")
    tools: dict[str, Callable] = {}
    for name in sorted(names):
        if name.startswith("db_readonly:"):
            tools[name] = _db_readonly_tool(name.split(":", 1)[1], role, db_query, evidence_sink)
        elif name == "active_pay_query":
            tools[name] = _pay_query_tool(pay_query, evidence_sink)
        elif name == "order_timeline":
            tools[name] = _timeline_tool(order_timeline, evidence_sink)
        elif name == "trade_events":
            tools[name] = _trade_events_tool(trade_events, evidence_sink)
        elif name == "search_runbook":
            tools[name] = _runbook_tool(runbook_search)
    return tools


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
        if not isinstance(value, int) or isinstance(value, bool) or value < 1:
            return {}, f"invalid-params:value:{key}"
        if key == "limit" and value > MAX_ROWS:
            return {}, "invalid-params:value:limit"
    return given, None


def _db_readonly_tool(query_id: str, role: str, db_query, evidence_sink) -> Callable:
    """构造某条 db_readonly 查询的闭包：参数校验 → 注入执行 → 行截断 → 仅成功时写 evidence_sink。"""
    spec = QUERY_CATALOG_BY_ID[query_id]
    tool_name = f"db_readonly:{query_id}"

    async def call(params: Mapping[str, Any]) -> dict:
        validated, error = _validate_params(spec, params)
        if error:
            return {"ok": False, "tool": tool_name, "reason": error}
        if db_query is None:
            return {"ok": False, "tool": tool_name, "reason": "db-not-configured"}
        try:
            rows = list(db_query(spec.sql, validated) or [])
        except Exception as exc:   # 注入依赖失败一律降级为信封，不把异常抛给调用方
            return {"ok": False, "tool": tool_name, "reason": f"db-error:{type(exc).__name__}"}
        truncated = len(rows) > MAX_ROWS
        rows = rows[:MAX_ROWS]
        evidence_id = None
        if evidence_sink is not None:
            evidence_id = evidence_sink({"domain": role, "source_type": 1, "reference_id": query_id,
                                         "payload": {"params": validated, "row_count": len(rows)}})
        return {"ok": True, "tool": tool_name, "data": rows, "truncated": truncated,
                "evidence_id": evidence_id}

    return call


def _pay_query_tool(pay_query, evidence_sink) -> Callable:
    """构造 `active_pay_query(order_sn)`：支付通道实时查单，白名单只挂给支付域 B。"""

    async def call(params: Mapping[str, Any]) -> dict:
        tool_name = "active_pay_query"
        order_sn = params.get("order_sn") if isinstance(params, Mapping) else None
        if not isinstance(order_sn, str) or not order_sn.strip():
            return {"ok": False, "tool": tool_name, "reason": "invalid-params:order_sn"}
        if pay_query is None:
            return {"ok": False, "tool": tool_name, "reason": "channel-not-configured"}
        try:
            result = await pay_query(order_sn.strip())
        except Exception as exc:
            return {"ok": False, "tool": tool_name, "reason": f"channel-error:{type(exc).__name__}"}
        if not isinstance(result, Mapping):
            return {"ok": False, "tool": tool_name, "reason": "channel-bad-shape"}
        out = dict(result)
        if result.get("ok") and evidence_sink is not None:
            data = result.get("data") or {}
            out["evidence_id"] = evidence_sink({"domain": "B", "source_type": 2,
                                                "reference_id": order_sn.strip(),
                                                "payload": {"trade_status": data.get("trade_status"),
                                                            "amount": data.get("amount")}})
        return out

    return call


def _timeline_tool(order_timeline, evidence_sink) -> Callable:
    """构造 `order_timeline(order_id)`：订单操作时间线，白名单只挂给订单域 A。"""

    async def call(params: Mapping[str, Any]) -> dict:
        tool_name = "order_timeline"
        order_id = params.get("order_id") if isinstance(params, Mapping) else None
        if not isinstance(order_id, int) or isinstance(order_id, bool) or order_id < 1:
            return {"ok": False, "tool": tool_name, "reason": "invalid-params:order_id"}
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
            out["evidence_id"] = evidence_sink({"domain": "A", "source_type": 2,
                                                "reference_id": f"order:{order_id}",
                                                "payload": {"history": len(data.get("history") or [])}})
        return out

    return call


def _trade_events_tool(trade_events, evidence_sink) -> Callable:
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
            out["evidence_id"] = evidence_sink({"domain": "E", "source_type": 2,
                                                "reference_id": f"trade-events:{order_id}",
                                                "payload": {"event_count": len(rows),
                                                            "event_types": sorted({str(r.get("event_type"))
                                                                                   for r in rows if isinstance(r, Mapping)})}})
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
