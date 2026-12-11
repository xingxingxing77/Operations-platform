# -*- coding: utf-8 -*-
"""MallOps 数据通路登记表（A-P4 的唯一登记处）。

规则：**业务事实优先走 Java 只读接口；直连数据库只补 Java 没有接口的跨表对账。**
本模块只放登记数据，不连库、不建客户端、不导入 `ops_rules` / `ops_tools`，
因此运行期（工具信封）与测试（审计）可以共用同一份事实，不会形成循环依赖。

三段登记：

1. `BUSINESS_TABLES`：每条运行期 SQL 实际打到的业务表逐张写"为什么必须直连数据库"。
   `ops_` 开头的控制面账表按前缀整体处理，不进这张表。
2. `TOOL_SOURCES`：具名工具的设计执行通道 + 生产是否接线；12 条 `db_readonly:*`
   统一按前缀归 `db_readonly`，不逐条重复登记。
3. `WRITE_EXEMPTIONS`：允许写业务表的文件/目录及理由（写审计的豁免清单）。

判据口径见 `tests/test_ops_data_paths.py` 与 `docs/backend/ops-data-paths.md`。
登记表与运行期对象**双向相等**：少登记红，多登记也红（防止登记表变成垃圾桶）。
"""

from __future__ import annotations

import re
from dataclasses import dataclass

#: 工具来源三档（与方案 A-P4 的交付口径逐字一致）
SOURCE_DB_READONLY = "db_readonly"
SOURCE_JAVA_HTTP = "java_http"
SOURCE_MIDDLEWARE = "middleware"

VALID_TOOL_SOURCES = frozenset({SOURCE_DB_READONLY, SOURCE_JAVA_HTTP, SOURCE_MIDDLEWARE})

#: `db_readonly:*` 前缀：这批查询统一归数据库只读组，生产已接线
DB_TOOL_PREFIX = "db_readonly:"

#: 理由里不允许出现的占位词（整串比较，避免把"无法""无关"这类正常词误判成占位）
PLACEHOLDER_REASONS = frozenset({"tbd", "todo", "待补", "待定", "暂无", "无", "没有", "none", "n/a"})

#: 理由的最小长度（去首尾空格后）；防止写"无"或两个字糊弄
MIN_REASON_LENGTH = 10

#: 写语句审计的扫描根（相对 `mall-ai/`）；`.venv` / `__pycache__` 不扫
WRITE_SCAN_ROOTS = ("app", "jobs", "tests", "probes", "evals", "rerank_server")

#: 写语句识别：只认真正的写目标，避免把 `ON DUPLICATE KEY UPDATE 列名` 误当表名
WRITE_STATEMENT_PATTERN = re.compile(
    r"\b(?:INSERT|REPLACE)\s+INTO\s+`?([A-Za-z_][A-Za-z0-9_]*)`?"
    r"|\bDELETE\s+FROM\s+`?([A-Za-z_][A-Za-z0-9_]*)`?"
    r"|\bUPDATE\s+`?([A-Za-z_][A-Za-z0-9_]*)`?\s+SET",
    re.IGNORECASE,
)

#: SQL 读语句里的表名（FROM / JOIN 后第一个标识符）；与既有审计测试同一口径
SQL_TABLE_PATTERN = re.compile(
    r"\b(?:FROM|JOIN)\s+`?([A-Za-z_][A-Za-z0-9_]*)`?", re.IGNORECASE)


@dataclass(frozen=True)
class ToolSource:
    """一个工具的设计来源与生产接线状态。

    `group` 是设计上的执行通道（不是当前运行期实际走到了哪条分支）；
    `wired` 表示生产装配是否真的把这个数据源传进去了。
    """

    group: str
    wired: bool
    note: str = ""


#: 10 张业务表：每条运行期 SQL 实际打到的表，必须逐张写"为什么必须直连数据库"。
#: 表名来自三处运行期对象：规则 SQL、工具查询目录 SQL、检测器取上界用的对象表名。
BUSINESS_TABLES: dict[str, str] = {
    "oms_order": (
        "本地检测要按时间窗和状态组合批量找候选订单，Java 现成只读接口只按订单号查单点，"
        "没有窗口扫描能力"
    ),
    "oms_order_item": (
        "下单幂等检测要订单表自连接并关联商品明细，属于 Java 没有等价接口的跨表对账"
    ),
    "oms_order_operate_history": (
        "诊断时间线要按订单号读全部操作历史行，Java 侧没有该内部只读接口"
    ),
    "oms_order_return_apply": (
        "退款与售后超期检测要按时间窗扫全部申请单，Java 只有单订单售后子集"
    ),
    "pms_sku_stock": (
        "低库存检测要按配置阈值扫全部 SKU 并与在途订单对账，Java 库存异常口只返回负库存"
    ),
    "sms_coupon_history": (
        "取消链未回退券要券历史与订单状态跨表对账，Java 没有等价联表判定接口"
    ),
    "ums_member": (
        "积分与权益一致性要会员余额和积分流水跨表对账，Java 没有等价跨表接口"
    ),
    "ums_integration_change_history": (
        "积分流水一致性要按会员与订单范围扫流水，Java 没有窗口扫描接口"
    ),
    "pms_es_sync_fail_log": (
        "ES 失败账要按 PENDING 状态批量扫描；Java 列表口已存在，"
        "本轮按 A-P4 裁决只登记不改执行路径，迁移留待后续批次"
    ),
    "pms_comment_ai_fail_log": (
        "评论 AI 失败账要按 PENDING 状态批量扫描；Java 列表口已存在，"
        "本轮按 A-P4 裁决只登记不改执行路径，迁移留待后续批次"
    ),
}


#: 5 个具名工具的设计通道与接线状态；12 条 `db_readonly:*` 走 DEFAULT_DB_TOOL_SOURCE。
TOOL_SOURCES: dict[str, ToolSource] = {
    "active_pay_query": ToolSource(
        SOURCE_JAVA_HTTP, True, "portal /internal/ops/pay-query，生产已注入"),
    "trade_events": ToolSource(
        SOURCE_JAVA_HTTP, True, "portal /internal/ops/trade-events，生产已注入"),
    "order_timeline": ToolSource(
        SOURCE_JAVA_HTTP, False,
        "设计走 portal 时间线；生产装配显式传 None，运行期降级，补接线只需传入现成本地实现"),
    "search_runbook": ToolSource(
        SOURCE_MIDDLEWARE, False,
        "ES 手册检索；生产只装配 A~E 五域，该工具挂的 analyst/planner 生产不装配"),
    "redis_stock_mismatch": ToolSource(
        SOURCE_MIDDLEWARE, False,
        "Redis 库存对账；生产装配未注入 redis_query，运行期恒返回未配置"),
}

#: 12 条只读查询的统一登记（按前缀生效，不逐条重复）
DEFAULT_DB_TOOL_SOURCE = ToolSource(SOURCE_DB_READONLY, True, "只读查询目录，生产已注入 db_query")


def source_of_tool(tool_name: str) -> ToolSource:
    """返回工具的设计来源与接线状态；未知工具返回 unknown/未接线，供审计判红。"""
    if tool_name.startswith(DB_TOOL_PREFIX):
        return DEFAULT_DB_TOOL_SOURCE
    return TOOL_SOURCES.get(tool_name, ToolSource("unknown", False, "未登记工具"))


#: 允许写业务表的文件/目录（相对 `mall-ai/`）及理由；理由同样按最小长度校验。
#: 目录用结尾 `/` 表示；测试会反查路径存在且确实含业务表写语句。
WRITE_EXEMPTIONS: dict[str, str] = {
    "jobs/ops_live16.py": (
        "活体 16 案工装直接造数和清理订单、订单商品、库存三张业务表，走容器内 MySQL 命令行"
    ),
    "jobs/corpus_gen.py": (
        "只把 INSERT 语句写成 .sql 语料文件，不连库也不执行"
    ),
    "tests/": (
        "真库档测试要造订单、售后单等业务数据，属于夹具而非产品写路径"
    ),
}


def is_write_exempt(relative_path: str) -> bool:
    """判断仓库相对路径是否在写审计豁免清单内（精确文件或目录前缀）。"""
    path = relative_path.replace("\\", "/")
    for prefix in WRITE_EXEMPTIONS:
        if prefix.endswith("/"):
            if path.startswith(prefix):
                return True
        elif path == prefix:
            return True
    return False


def reason_is_valid(reason: str | None) -> bool:
    """理由合法性：非空、去空格够长、不是占位词（整串比较）。"""
    if not isinstance(reason, str):
        return False
    text = reason.strip()
    return len(text) >= MIN_REASON_LENGTH and text.casefold() not in PLACEHOLDER_REASONS
