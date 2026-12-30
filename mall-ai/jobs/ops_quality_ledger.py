# -*- coding: utf-8 -*-
"""C-P0 检测质量账本 CLI（只读）：按规则输出事件数 / 检出次数 / 误报 / 确认率 / MTTR。

用法：
  python -m jobs.ops_quality_ledger                          # 最近 30 天，表格
  python -m jobs.ops_quality_ledger --days 7 --format json
  python -m jobs.ops_quality_ledger --all                    # 不限时间

只走 `ops_reader`：SQL 只有 SELECT，不写库、不改产品接口；也只要 reader 口令，
⛔ 不因为 `DbConfig.from_env` 还会要 writer 口令就把写权限带进只读作业。

退出码：0 = 成功；2 = 配置/连接/查询失败（缺口令、库不可达等）。
"""

from __future__ import annotations

import argparse
import json
import os
import sys

from app import db_ops, ops_quality, ops_rules

#: 只看最近 N 天：`INTERVAL %(days)s DAY` 是参数占位，⛔ 不拼字符串
LEDGER_SQL_SINCE = (
    "SELECT fingerprint, status, detected_at, resolved_at, detect_count"
    " FROM ops_incident"
    " WHERE detected_at >= NOW() - INTERVAL %(days)s DAY"
    " ORDER BY detected_at"
)

#: `--all` 用：不做时间过滤（老数据回看时才用）
LEDGER_SQL_ALL = (
    "SELECT fingerprint, status, detected_at, resolved_at, detect_count"
    " FROM ops_incident"
    " ORDER BY detected_at"
)


def load_rows(db_query, *, days: int | None) -> list[dict]:
    """执行一条只读 SELECT；`db_query(sql, params)` 由调用方注入，测试可传假函数。"""
    if days is None:
        return db_query(LEDGER_SQL_ALL, {})
    return db_query(LEDGER_SQL_SINCE, {"days": days})


#: AG-P2（09 §4.1）：`ops_audit_event` 中 FALSE_POSITIVE 按规则前缀 + reason_code 只读分组计数。
#: 规则前缀取事件指纹首段（与 `ops_quality.rule_id_of` 同一口径：`SUBSTRING_INDEX(i.fingerprint, ':', 1)`）；
#: 时间窗按审计 `create_time`（默认最近 days 天，`--all` 用无窗版本）。
FP_REASON_SQL_SINCE = (
    "SELECT SUBSTRING_INDEX(i.fingerprint, ':', 1) AS rule_id,"
    " JSON_UNQUOTE(JSON_EXTRACT(a.detail, '$.reason_code')) AS reason_code,"
    " COUNT(*) AS cnt"
    " FROM ops_audit_event a JOIN ops_incident i ON i.id = a.incident_id"
    " WHERE a.action = 'FALSE_POSITIVE'"
    " AND JSON_EXTRACT(a.detail, '$.reason_code') IS NOT NULL"
    " AND a.create_time >= NOW() - INTERVAL %(days)s DAY"
    " GROUP BY rule_id, reason_code"
)
FP_REASON_SQL_ALL = (
    "SELECT SUBSTRING_INDEX(i.fingerprint, ':', 1) AS rule_id,"
    " JSON_UNQUOTE(JSON_EXTRACT(a.detail, '$.reason_code')) AS reason_code,"
    " COUNT(*) AS cnt"
    " FROM ops_audit_event a JOIN ops_incident i ON i.id = a.incident_id"
    " WHERE a.action = 'FALSE_POSITIVE'"
    " AND JSON_EXTRACT(a.detail, '$.reason_code') IS NOT NULL"
    " GROUP BY rule_id, reason_code"
)
#: 兼容导出名（只读 SELECT；`load_false_positive_reasons_by_rule` 用带窗版本）
FP_REASON_SQL = FP_REASON_SQL_SINCE


def load_false_positive_reasons_by_rule(db_query, days: int | None) -> dict[str, dict[str, int]]:
    """只读聚合：`{rule_id: {reason_code: 次数}}`；无数据返回 `{}`（不编造）。"""
    rows = db_query(FP_REASON_SQL_ALL if days is None else FP_REASON_SQL_SINCE,
                    {} if days is None else {"days": days})
    out: dict[str, dict[str, int]] = {}
    for row in rows or []:
        if not isinstance(row, dict):
            continue
        rule_id = str(row.get("rule_id") or "").strip()
        reason = str(row.get("reason_code") or "").strip()
        if not rule_id or not reason:
            continue
        try:
            count = int(row.get("cnt") or 0)
        except (TypeError, ValueError):
            continue
        if count <= 0:
            continue
        bucket = out.setdefault(rule_id, {})
        bucket[reason] = bucket.get(reason, 0) + count
    return out


def _positive_int(text: str) -> int:
    try:
        value = int(text)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f"需要正整数，实际：{text}") from exc
    if value <= 0:
        raise argparse.ArgumentTypeError(f"需要正整数，实际：{text}")
    return value


def _reader_config(env: dict[str, str] | None = None) -> db_ops.DbConfig:
    """只构造只读账号的配置；缺 `MALL_OPS_READER_PASSWORD` 直接报错，不取默认口令。"""
    env = os.environ if env is None else env
    password = (env.get("MALL_OPS_READER_PASSWORD") or "").strip()
    if not password:
        raise db_ops.DbError(
            "缺环境变量 MALL_OPS_READER_PASSWORD（口令只走环境变量，⛔ 不进文件/日志）")
    return db_ops.DbConfig(
        host=(env.get("MALL_OPS_DB_HOST") or "127.0.0.1").strip(),
        port=int(env.get("MALL_OPS_DB_PORT") or 3307),
        database=(env.get("MALL_OPS_DB_NAME") or "mall").strip(),
        reader_password=password,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="jobs.ops_quality_ledger",
        description="按规则汇总 ops_incident 的命中/误报/确认率/MTTR（只读）")
    parser.add_argument("--days", type=_positive_int, default=30,
                        help="按 detected_at 回看天数（默认 30）")
    parser.add_argument("--all", action="store_true", help="不限时间（优先于 --days）")
    parser.add_argument("--format", choices=("table", "json"), default="table")
    args = parser.parse_args(argv)

    try:
        config = _reader_config()
        connection = db_ops.open_reader(config)
    except db_ops.DbError as exc:
        print(f"配置错误：{exc}", file=sys.stderr)
        return 2
    except Exception as exc:
        print(f"连接失败：{type(exc).__name__}: {exc}", file=sys.stderr)
        return 2

    days_arg = None if args.all else args.days
    fp_reasons: dict[str, dict[str, int]] = {}
    try:
        rows = load_rows(lambda sql, params: db_ops.scan(connection, sql, params),
                         days=days_arg)
        # AG-P2 · 09 §4.1：FALSE_POSITIVE 按原因聚合（只读；失败降级为空并告警，不拖垮主账本）
        try:
            fp_reasons = load_false_positive_reasons_by_rule(
                lambda sql, params: db_ops.scan(connection, sql, params), days_arg)
        except Exception as exc:  # noqa: BLE001
            print(f"误报原因聚合失败（该字段置空）：{type(exc).__name__}: {exc}", file=sys.stderr)
            fp_reasons = {}
    except Exception as exc:
        print(f"查询失败：{type(exc).__name__}: {exc}", file=sys.stderr)
        return 2
    finally:
        connection.close()

    # unknown_count：首版无检测作业持久化上报源，CLI 同样缺省为 0（与路由一致，不编造）
    ledger = ops_quality.build_ledger(rows, known_rule_ids=ops_rules.RULES_BY_ID.keys(),
                                      false_positive_reasons=fp_reasons)
    if args.format == "json":
        print(json.dumps(ops_quality.ledger_as_dict(ledger), ensure_ascii=False,
                         indent=2, default=str))
    else:
        print(ops_quality.render_table(ledger))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
