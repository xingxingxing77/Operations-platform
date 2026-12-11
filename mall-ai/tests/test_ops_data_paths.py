# -*- coding: utf-8 -*-
"""A-P4 数据通路审计（判据落点）。

三组硬关系：

1. 运行期 SQL 实际打到的业务表集合 == `data_paths.BUSINESS_TABLES` 的键集合（双向相等）。
   表名从运行期对象取：规则 SQL、工具查询目录 SQL、检测器取上界用的对象表名；不扫注释文本。
2. 每条 `source=sql` 规则必须有合法的 `data_path_reason`；非 SQL 规则必须为 None。
3. 17 个工具全部有来源分组；信封带上 `source_group` / `source_wired`。
4. 写语句目标表必须是 `ops_*`，否则文件必须在 `WRITE_EXEMPTIONS` 且理由成立。

本文件只读运行期对象与仓库文本，不连库、不起服务。
"""

from __future__ import annotations

from pathlib import Path

from app import data_paths, ops_rules
from app.tools import ops_tools

MALL_AI_ROOT = Path(__file__).resolve().parents[1]


def _tables_of(sql: str) -> set[str]:
    """从一条 SQL 里取 FROM / JOIN 后的表名（与既有审计测试同一口径）。"""
    return {m.group(1).lower() for m in data_paths.SQL_TABLE_PATTERN.finditer(sql or "")}


def _runtime_business_tables() -> set[str]:
    """三处运行期来源的并集：SQL 规则、工具查询目录、检测器取上界的对象表。"""
    tables: set[str] = set()
    for rule in ops_rules.RULES:
        if rule.source != "sql":
            continue
        tables |= _tables_of(rule.sql or "")
        # `_upper_bound()` 用 `FROM {rule.object_name}` 取本轮上界，也是一条真实读路径
        tables.add(str(rule.object_name).lower())
    for spec in ops_tools.QUERY_CATALOG:
        tables |= _tables_of(spec.sql)
    return tables


def _all_tool_names() -> set[str]:
    names: set[str] = set()
    for tool_names in ops_tools.TOOL_WHITELIST.values():
        names |= set(tool_names)
    return names


def test_business_tables_match_runtime_sources_both_ways():
    actual = _runtime_business_tables()
    registered = set(data_paths.BUSINESS_TABLES)
    assert actual == registered, (
        f"业务表登记与运行期不一致：未登记 {sorted(actual - registered)}；"
        f"登记了但没人用 {sorted(registered - actual)}"
    )
    assert not any(table.startswith("ops_") for table in registered), (
        "ops_* 是控制面账表，按前缀整体处理，⛔ 不逐张登记进业务表"
    )


def test_every_business_table_reason_is_valid():
    for table, reason in data_paths.BUSINESS_TABLES.items():
        assert data_paths.reason_is_valid(reason), f"{table} 的理由不合法：{reason!r}"


def test_sql_rules_have_data_path_reason_and_others_do_not():
    for rule in ops_rules.RULES:
        if rule.source == "sql":
            assert data_paths.reason_is_valid(rule.data_path_reason), (
                f"{rule.rule_id} 是 SQL 规则但没有合法 data_path_reason"
            )
        else:
            assert rule.data_path_reason is None, (
                f"{rule.rule_id} 来源是 {rule.source}，不应填 data_path_reason"
            )


def test_all_whitelisted_tools_have_source_group():
    names = _all_tool_names()
    assert names, "TOOL_WHITELIST 展平后为空，审计无从谈起"
    for name in sorted(names):
        source = data_paths.source_of_tool(name)
        assert source.group in data_paths.VALID_TOOL_SOURCES, (
            f"{name} 的来源分组非法：{source.group}"
        )
    named = {name for name in names if not name.startswith(data_paths.DB_TOOL_PREFIX)}
    assert named == set(data_paths.TOOL_SOURCES), (
        f"具名工具登记不相等：未登记 {sorted(named - set(data_paths.TOOL_SOURCES))}；"
        f"多登记 {sorted(set(data_paths.TOOL_SOURCES) - named)}"
    )
    # 未接线的事实必须显式登记，⛔ 不能把"已分组"当成"已接线"
    for name in ("order_timeline", "search_runbook", "redis_stock_mismatch"):
        assert data_paths.source_of_tool(name).wired is False, f"{name} 生产未接线"
    for name in ("active_pay_query", "trade_events"):
        assert data_paths.source_of_tool(name).wired is True, f"{name} 生产已接线"


def test_tool_envelope_carries_source_fields():
    db_env = ops_tools._stamp_trace_fields(
        {"ok": True, "tool": "db_readonly:order_snapshot"}, "db_readonly:order_snapshot")
    assert db_env["source_group"] == data_paths.SOURCE_DB_READONLY
    assert db_env["source_wired"] is True
    assert db_env["attempts"] == 1 and db_env["dependency"] == "db"

    timeline_env = ops_tools._stamp_trace_fields(
        {"ok": False, "tool": "order_timeline", "error": "tool-timeout"}, "order_timeline")
    assert timeline_env["source_group"] == data_paths.SOURCE_JAVA_HTTP
    assert timeline_env["source_wired"] is False


def _iter_scan_files():
    for root in data_paths.WRITE_SCAN_ROOTS:
        base = MALL_AI_ROOT / root
        if not base.is_dir():
            continue
        for path in base.rglob("*.py"):
            if ".venv" in path.parts or "__pycache__" in path.parts:
                continue
            yield path


def _business_writes_in(path: Path) -> set[str]:
    text = path.read_text(encoding="utf-8", errors="replace")
    found: set[str] = set()
    for match in data_paths.WRITE_STATEMENT_PATTERN.finditer(text):
        table = (match.group(1) or match.group(2) or match.group(3) or "").lower()
        if table and not table.startswith("ops_"):
            found.add(table)
    return found


def test_write_statements_stay_in_ops_or_exemptions():
    offenders: list[str] = []
    for path in _iter_scan_files():
        rel = path.relative_to(MALL_AI_ROOT).as_posix()
        tables = _business_writes_in(path)
        if tables and not data_paths.is_write_exempt(rel):
            offenders.append(f"{rel} -> {sorted(tables)}")
    assert not offenders, "发现未豁免的业务表写语句：" + "；".join(sorted(offenders))


def test_write_exemptions_are_real_and_actually_used():
    for prefix, reason in data_paths.WRITE_EXEMPTIONS.items():
        assert data_paths.reason_is_valid(reason), f"{prefix} 的豁免理由不合法"
        target = MALL_AI_ROOT / prefix.rstrip("/")
        assert target.exists(), f"豁免路径不存在（僵尸豁免）：{prefix}"
        files = [target] if target.is_file() else [
            p for p in target.rglob("*.py")
            if ".venv" not in p.parts and "__pycache__" not in p.parts
        ]
        assert any(_business_writes_in(p) for p in files), (
            f"豁免路径里没有业务表写语句：{prefix}（⛔ 不给不写业务表的文件发豁免）"
        )
