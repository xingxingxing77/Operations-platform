# -*- coding: utf-8 -*-
"""按域固定采集面：单图臂与多 Agent 臂共用的“场景必需证据一轮采齐”。

两臂同尺的采集计划只在这里定义一次：
- 单图臂按域顺序逐工具调用（确定性采集，无 LLM 决策）；
- 多 Agent 臂在调查员产出之后，对**本域尚未落证据**的工具补采一次（调查员漏调/输出漂移
  不再等于该域无证据；补采只读、不新增模型调用）。

`skip_tools` 由调用方按证据账里已有的 query_id 计算，保证同一轮不重复调用。
"""

from __future__ import annotations

import asyncio
from typing import Any, Callable, Iterable, Mapping

from app import ops_scenarios
from app.tools import ops_tools

#: 单图臂的默认采集面：A/B/E 常驻；C/D 由场景的必派域追加。
SINGLE_DOMAINS: tuple[str, ...] = ("A", "B", "E")

#: 域 → 固定调用的工具名（每个工具都在该域 `TOOL_WHITELIST` 内；参数形状见 `params_for`）。
SINGLE_TOOLS: dict[str, tuple[str, ...]] = {
    "A": ("db_readonly:order_snapshot", "db_readonly:order_history"),
    "B": ("active_pay_query", "db_readonly:payment_facts"),
    "C": ("db_readonly:order_stock_items", "redis_stock_mismatch"),
    "D": ("db_readonly:coupon_state", "db_readonly:return_apply_state",
          "db_readonly:points_snapshot", "db_readonly:points_history"),
    "E": ("db_readonly:order_history", "trade_events"),
}

#: C 域按订单明细补查库存快照（与多 Agent 的 `_auto_follow_stock` 同一条固定链路）
STOCK_TOOL = "db_readonly:stock_snapshot"
MAX_AUTO_FOLLOW_SKUS = 2

#: `db_readonly:order_history` / 明细类查询的固定 limit（参数缺 `limit` 会被工具层拒绝）
HISTORY_LIMIT = 10
STOCK_ITEMS_LIMIT = 10
DETAIL_LIMIT = 10


def params_for(tool: str, *, order_id: int, order_sn: str,
               incident: Mapping[str, Any] | None = None,
               object_ids: Mapping[str, Any] | None = None) -> dict | None:
    """按工具名给出固定参数；参数键集必须与工具层 `_validate_params` 的要求完全一致。

    缺少对象 id 时返回 None（采集层记为 `missing-param:*`，不拿别的 id 冒充）。
    """
    incident = incident or {}
    object_ids = object_ids or {}
    if tool == "active_pay_query":
        return {"order_sn": order_sn}
    if tool == "db_readonly:order_history":
        return {"order_id": order_id, "limit": HISTORY_LIMIT}
    if tool == "db_readonly:order_stock_items":
        return {"order_id": order_id, "limit": STOCK_ITEMS_LIMIT}
    if tool in ("db_readonly:coupon_state", "db_readonly:points_history"):
        return {"order_id": order_id, "limit": DETAIL_LIMIT}
    if tool == "db_readonly:points_snapshot":
        return {"order_id": order_id}
    if tool == "db_readonly:return_apply_state" or tool == "db_readonly:refund_state":
        apply_id = incident.get("apply_id") or object_ids.get("apply_id")
        return ({"apply_id": apply_id}
                if isinstance(apply_id, int) and not isinstance(apply_id, bool) and apply_id > 0
                else None)
    if tool == "redis_stock_mismatch":
        sid = incident.get("seckill_goods_id")
        return ({"seckill_goods_id": sid}
                if isinstance(sid, int) and not isinstance(sid, bool) and sid > 0
                else None)
    if tool == "db_readonly:es_sync_fail_list":
        return {"limit": HISTORY_LIMIT}
    if tool == STOCK_TOOL:
        sku = incident.get("sku_id") or object_ids.get("sku_id")
        return ({"sku_id": sku}
                if isinstance(sku, int) and not isinstance(sku, bool) and sku > 0
                else None)
    if tool == "trade_events":
        return {"order_id": order_id}
    return {"order_id": order_id}


def scenario_extra_tools(spec, domain: str) -> tuple[str, ...]:
    """场景声明的证据 kind 里，落在本域白名单但不在固定计划内的工具。

    例：退款场景的 B 域要 `refund_state`、ES 场景的 E 域要 `es_sync_fail_list`；
    固定计划不常驻这两条，避免每个案件都多查一次无关表。
    """
    if spec is None:
        return ()
    fixed = set(SINGLE_TOOLS.get(domain, ()))
    whitelist = ops_tools.TOOL_WHITELIST.get(domain, frozenset())
    extras: list[str] = []
    for ev in spec.evidence_requirements:
        tool = ev.kind if ev.kind in ("active_pay_query", "trade_events") \
            else f"db_readonly:{ev.kind}"
        if tool not in whitelist or tool in fixed or tool in extras:
            continue
        extras.append(tool)
    return tuple(extras)


def deterministic_domains(spec) -> tuple[str, ...]:
    """P3 确定性派单域 = 必派域 + strict 假设必需证据所在的合法域。

    例：超时未关场景必派 A/E，但 H1 的严格证据 active_pay_query/payment_facts 只在 B 域，
    不补 B 就无法用通道读数反证 H1/H3（2026-11-02 本地 qwen 现证：只派 A/E 时 H3 抢 top1）。
    只加注册表允许的域（必派 ∪ 扩派），⛔ 不越权。
    """
    if spec is None:
        return ()
    allowed = tuple(dict.fromkeys((*spec.required_domains, *spec.allowed_expansion_domains)))
    domains = list(spec.required_domains)
    for hid in spec.strict_hypotheses:
        hspec = ops_scenarios.HYPOTHESIS_BY_ID.get(hid)
        if hspec is None:
            continue
        for kind in hspec.required_evidence:
            tool = kind if kind in ("active_pay_query", "trade_events") else f"db_readonly:{kind}"
            for domain in allowed:
                if domain not in domains and tool in ops_tools.TOOL_WHITELIST.get(domain, ()):
                    domains.append(domain)
    return tuple(domains)


def required_tools_for(spec, domain: str) -> tuple[str, ...]:
    """场景必需证据（含 strict 假设的 required_evidence）落在本域白名单的工具，按依赖排序。

    多 Agent 补采只跑这张最小表（⛔ 不把整张固定计划都跑一遍）；C 域的库存快照前面
    固定加一条订单明细，用来发现 sku（没有 incident.sku_id 时的唯一来源）。
    """
    if spec is None:
        return ()
    whitelist = ops_tools.TOOL_WHITELIST.get(domain, frozenset())
    kinds: list[str] = []
    for ev in spec.evidence_requirements:
        if ev.kind not in kinds:
            kinds.append(ev.kind)
    for hid in spec.strict_hypotheses:
        hspec = ops_scenarios.HYPOTHESIS_BY_ID.get(hid)
        if hspec is None:
            continue
        for kind in hspec.required_evidence:
            if kind not in kinds:
                kinds.append(kind)
    tools: list[str] = []
    for kind in kinds:
        tool = kind if kind in ("active_pay_query", "trade_events") else f"db_readonly:{kind}"
        if tool in whitelist and tool not in tools:
            tools.append(tool)
    if "db_readonly:stock_snapshot" in tools and "db_readonly:order_stock_items" in whitelist:
        if "db_readonly:order_stock_items" not in tools:
            tools.insert(0, "db_readonly:order_stock_items")
    return tuple(tools)


def _missing_hint(tool: str) -> str:
    if tool == "redis_stock_mismatch":
        return "seckill_goods_id"
    if tool in ("db_readonly:return_apply_state", "db_readonly:refund_state"):
        return "apply_id"
    return tool


async def _call_one_row(domain: str, tools: Mapping[str, Callable],
                        name: str, params: dict | None, missing_key: str | None = None) -> dict:
    """调用单个工具并返回结果行（不落 out，便于并行后按序合并）。"""
    if params is None:
        return {"domain": domain, "tool": name, "params": {},
                "ok": False, "reason": f"missing-param:{missing_key or name}", "data": None}
    if name not in tools:   # 域白名单不含这个工具：如实记录原因，不静默跳过
        return {"domain": domain, "tool": name, "params": params,
                "ok": False, "reason": "tool-not-in-whitelist", "data": None}
    try:
        env = await tools[name](params)
    except Exception as exc:   # noqa: BLE001 —— 单工具异常转失败信封，不熔断同域其它工具
        return {"domain": domain, "tool": name, "params": params,
                "ok": False, "reason": f"tool-exception:{type(exc).__name__}", "data": None}
    return {"domain": domain, "tool": name, "params": params,
            "ok": bool(env.get("ok")), "reason": env.get("reason"),
            "data": env.get("data"), "evidence_id": env.get("evidence_id")}


async def _call_one(out: list[dict], domain: str, tools: Mapping[str, Callable],
                    name: str, params: dict | None, missing_key: str | None = None) -> dict | None:
    row = await _call_one_row(domain, tools, name, params, missing_key)
    out.append(row)
    return row


async def collect_domain_evidence(domain: str, tools: Mapping[str, Callable], *,
                                  order_id: int, order_sn: str,
                                  incident: Mapping[str, Any] | None = None,
                                  object_ids: Mapping[str, Any] | None = None,
                                  skip_tools: Iterable[str] = (),
                                  extra_tools: Iterable[str] = (),
                                  plan: Iterable[str] | None = None) -> list[dict]:
    """按固定计划采集**一个域**；返回逐条行读数（结果信封原样保留，不改变形状）。

    `skip_tools` 里的工具名整条跳过（多 Agent 补采用：已有证据的工具不再重复调用）。
    `extra_tools` 是场景声明、但不在固定计划里的域内工具（如 refund_state / es_sync_fail_list）。
    `plan` 显式给出采集表时覆盖固定计划 + extras（多 Agent 只跑场景必需工具）。
    C 域在拿到订单明细后按 `product_sku_id` 自动补查库存快照（最多两枚，与旧链路一致）。
    """
    skipped = set(skip_tools)
    if plan is None:
        plan = (*SINGLE_TOOLS.get(domain, ()), *extra_tools)
    plan = tuple(dict.fromkeys(plan))
    #: R4b：独立工具并行（最多 8 路）；C 域 order_stock_items → sku 快照是依赖链，分两段。
    #: 结果按原 plan 顺序回填（index 占位），⛔ 不靠 append 的完成顺序。
    results: dict[int, list[dict]] = {}
    called: set[str] = set()
    sem = asyncio.Semaphore(8)

    async def run(index: int, name: str, params: dict | None) -> None:
        async with sem:
            row = await _call_one_row(domain, tools, name, params, _missing_hint(name))
        results.setdefault(index, []).append(row)
        called.add(name)

    async def snapshot_row(sku: int) -> dict:
        async with sem:
            return await _call_one_row(domain, tools, STOCK_TOOL, {"sku_id": sku})

    pending: list[asyncio.Task] = []
    for index, name in enumerate(plan):
        if name in skipped:
            continue
        if (domain == "C" and name == "db_readonly:order_stock_items"
                and order_id <= 0 and params_for(STOCK_TOOL, order_id=order_id,
                                                 order_sn=order_sn, incident=incident)):
            continue   # C1/C4 的检测行只有 sku id：直接读库存快照，不拿 0 当订单号
        params = params_for(name, order_id=order_id, order_sn=order_sn,
                            incident=incident, object_ids=object_ids)
        if domain == "C" and name == "db_readonly:order_stock_items":
            # 依赖链第一段（串行）：先拿订单明细，再用它的 product_sku_id 并行补库存快照
            row = await _call_one_row(domain, tools, name, params, _missing_hint(name))
            results.setdefault(index, []).append(row)
            called.add(name)
            if row["ok"]:
                data = row.get("data")
                skus = [item.get("product_sku_id")
                        for item in (data if isinstance(data, list) else [])
                        if isinstance(item.get("product_sku_id"), int)
                        and not isinstance(item.get("product_sku_id"), bool)
                        and item.get("product_sku_id") > 0]
                unique = list(dict.fromkeys(skus))[:MAX_AUTO_FOLLOW_SKUS]
                if STOCK_TOOL not in skipped and unique:
                    results.setdefault(index, []).extend(
                        await asyncio.gather(*(snapshot_row(sku) for sku in unique)))
                    called.add(STOCK_TOOL)
            continue
        pending.append(asyncio.create_task(run(index, name, params)))
    if pending:
        await asyncio.gather(*pending)
    if (domain == "C" and STOCK_TOOL in plan and STOCK_TOOL not in skipped
            and STOCK_TOOL not in called):
        params = params_for(STOCK_TOOL, order_id=order_id, order_sn=order_sn, incident=incident)
        if params is not None:   # incident.sku_id 直读（C1/C4 生产形态）；没有就如实不做
            await run(plan.index(STOCK_TOOL), STOCK_TOOL, params)
    out: list[dict] = []
    for index in range(len(plan)):
        out.extend(results.get(index, []))
    return out
