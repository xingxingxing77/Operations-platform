# -*- coding: utf-8 -*-
"""新规则只读对账（P4-1）：跑 A7/A8/E3 的检测口径 + 各自的阴性对照（误报对照），只读不出账。

基本约束：
- 只读：全程只用 ops_reader 连接；⛔ 不开 writer、不写 ops_incident、不推进游标——
  正式入账走 `ops_detect_daemon --once --dry-run` 或常驻 sweep，本作业只产出对账读数；
- 对照成对：每条规则带一个阴性对照查询（与检测口径同构、只翻转命中条件）——
  对照数与健康面真实分布对得上、检测命中为 0 = 误报面干净的一手读数；
  命中 > 0 时打印明细供人工判读（本作业不判真伪，判读在人）；
- E3 的管理口凭据缺省跳过（读数标 skip，不打死）。

用法：
  MALL_OPS_* python -m jobs.ops_rule_probe               # 全部规则
  python -m jobs.ops_rule_probe --rule A7 --rule A8      # 点名
"""

from __future__ import annotations

import argparse
import json
import logging
import os

import httpx

from app import db_ops, ops_rules
from jobs import ops_detect

LOGGER = logging.getLogger("mall-ai.ops_rule_probe")

#: 阴性对照（误报对照）：与检测口径**同构、只翻转命中条件**——
#: A7 把「TTL 窗口内」翻成「窗口外」（SETNX 过期后的合法复购，⛔ 不该命中）；
#: A8 把「超 SLA」翻成「SLA 内」（健康待发货，⛔ 不该命中）；
#: E3 对照 = 同两条 DLQ 的零积压计数（健康队列面）。
CONTROLS: dict[str, str] = {
    "A7": (
        "SELECT COUNT(*) AS n"
        " FROM oms_order o1"
        " JOIN oms_order o2 ON o2.member_id = o1.member_id AND o2.pay_amount = o1.pay_amount"
        "   AND o2.id > o1.id"
        " WHERE o1.delete_status = 0 AND o2.delete_status = 0 AND o2.pay_type > 0"
        "   AND TIMESTAMPDIFF(SECOND, o1.create_time, o2.create_time) > %(dup_window)s"
        "   AND EXISTS (SELECT 1 FROM oms_order_item x JOIN oms_order_item y"
        "        ON y.order_id = o2.id AND y.product_id = x.product_id WHERE x.order_id = o1.id)"
    ),
    "A8": (
        "SELECT COUNT(*) AS n"
        " FROM oms_order"
        " WHERE status = 1 AND delete_status = 0"
        "   AND create_time >= NOW() - INTERVAL %(sla_days)s DAY"
    ),
    "E3": (
        # E3 无 SQL 对照：健康面 = 同两条队列的零积压计数，走管理口（见 probe_e3）
        ""
    ),
}


def probe_e3(http: httpx.Client) -> dict:
    """E3 对账：返回 {队列: 深度} 全量面 + 已积压行。凭据缺失时 status=skip。"""
    base = os.environ.get(ops_detect_mgmt_env(), ops_detect.DEFAULT_RABBITMQ_MGMT_URL)
    user = os.environ.get(ops_detect.RABBITMQ_USER_ENV, "")
    password = os.environ.get(ops_detect.RABBITMQ_PASSWORD_ENV, "")
    if not user or not password:
        return {"status": "skip", "note": "未配置 MALL_OPS_RABBITMQ_USER/PASSWORD（管理口凭据只走环境变量）"}
    rows = ops_detect.http_rabbitmq_dlq(http, base_url=base, user=user, password=password)
    backlog = {r["queue"]: r["messages"] for r in rows}
    return {"status": "ok", "queues": {name: backlog.get(name, 0) for name in ops_detect.DLQ_QUEUES},
            "backlogged": backlog}


def probe_rule(rule_id: str, reader, *, params: dict, http: httpx.Client | None = None) -> dict:
    """对一条规则出对账读数：检测命中（含 ≤5 行明细）+ 阴性对照计数。只读。"""
    rule = ops_rules.RULES_BY_ID[rule_id]
    out: dict = {"rule_id": rule_id, "incident_type": rule.incident_type, "source": rule.source}
    if rule.source == "http":
        out["probe"] = probe_e3(http) if http is not None else {"status": "skip", "note": "无 http 客户端"}
        return out
    hits = db_ops.scan(reader, rule.sql or "", {k: params[k] for k in rule.params})
    out["detect_hits"] = len(hits)
    out["hits_detail"] = [
        {k: str(row.get(k)) for k in row.keys() if k in
         ("id", "order_sn", "member_id", "pay_amount", "create_time", "dup_of_sn", "gap_seconds")}
        for row in hits[:5]
    ]
    control_sql = CONTROLS[rule_id]
    control = db_ops.scan(reader, control_sql, {k: params[k] for k in rule.params})
    out["control_healthy"] = int(control[0]["n"]) if control else None
    out["verdict"] = "clean" if not hits else "hits-found（明细见上，人工判读）"
    return out


def ops_detect_mgmt_env() -> str:
    """转发到 ops_detect 的环境变量名常量（避免本文件再抄一份字符串）。"""
    return ops_detect.RABBITMQ_MGMT_URL_ENV


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s %(message)s")
    ap = argparse.ArgumentParser(description="P4-1 新规则只读对账（误报对照）")
    ap.add_argument("--rule", action="append", default=None,
                    help="点名规则（可重复；缺省 A7/A8/E3 全跑）")
    args = ap.parse_args(argv)

    from app.config import load_settings
    settings = load_settings()
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    reader = db_ops.open_reader(cfg)
    params = {
        "dup_window": settings.ops_detect_dup_window_seconds,
        "sla_days": settings.ops_detect_unshipped_sla_days,
        "batch": settings.ops_detect_batch,
    }
    rule_ids = args.rule or ["A7", "A8", "E3"]
    with httpx.Client(trust_env=False, timeout=10.0) as http:
        results = [probe_rule(rid, reader, params=params, http=http) for rid in rule_ids]
    print(json.dumps({"params": {k: params[k] for k in ("dup_window", "sla_days")},
                      "results": results}, ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
