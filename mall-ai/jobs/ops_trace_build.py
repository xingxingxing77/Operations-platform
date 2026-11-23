# -*- coding: utf-8 -*-
"""订单 trace span 派生作业（P5-1）：读订单行 → 派生阶段 span → writer UPSERT 进 ops_trace_span。

基本约束：
- 派生是纯函数（app/ops_trace.py），本作业只做取数、落库与打印读数；缺段明示的语义在派生器里，
  这里不许顺手改状态、补时间；
- UPSERT 幂等：按 (trace_kind, trace_id, span_name) 唯一键整组覆盖，重复派生行数不增、derived_at 刷新；
  ⛔ 不发 DELETE（span 行是派生审计，重派生走覆盖）；
- --dry-run：只打印将要写入的 span，零写库（照 ops_rule_probe 的只读纪律）——缺段（MISSING/SKIPPED）
  照实打印，不静默；
- 口令只走环境变量（MALL_OPS_*，⛔ 进文件/日志）。

用法：
  MALL_OPS_* python -m jobs.ops_trace_build --order-sn SN123          # 派生并落库
  MALL_OPS_* python -m jobs.ops_trace_build --order-sn SN123 --dry-run # 只读预览
"""

from __future__ import annotations

import argparse
import json
import logging

from app import db_ops, ops_trace

LOGGER = logging.getLogger("mall-ai.ops_trace_build")

_UPSERT_SQL = (
    "INSERT INTO ops_trace_span"
    " (trace_kind, trace_id, span_name, parent_span_id, span_index,"
    "  start_time, end_time, status, source_ref, derived_at)"
    " VALUES (%(trace_kind)s, %(trace_id)s, %(span_name)s, %(parent_span_id)s, %(span_index)s,"
    "         %(start_time)s, %(end_time)s, %(status)s, %(source_ref)s, UTC_TIMESTAMP())"
    " ON DUPLICATE KEY UPDATE parent_span_id = VALUES(parent_span_id),"
    "  span_index = VALUES(span_index), start_time = VALUES(start_time),"
    "  end_time = VALUES(end_time), status = VALUES(status), source_ref = VALUES(source_ref),"
    "  derived_at = UTC_TIMESTAMP()"
)

_ORDER_BY_SN_SQL = (
    "SELECT id, order_sn, status, create_time, payment_time, delivery_time,"
    " receive_time, comment_time"
    " FROM oms_order WHERE order_sn = %(order_sn)s AND delete_status = 0"
    " ORDER BY id DESC LIMIT 1"
)


def draft_to_row(draft: ops_trace.SpanDraft, trace_id: str, trace_kind: str = "ORDER") -> dict:
    """SpanDraft → UPSERT 参数行。trace_kind 必须与域一致——首版硬编码 ORDER 曾把 run 域行
    插错命名空间（waterfall 按 kind 过滤直接查无），P5-3 现证后参数化。"""
    return {
        "trace_kind": trace_kind,
        "trace_id": trace_id,
        "span_name": draft.span_name,
        "parent_span_id": None,
        "span_index": draft.span_index,
        "start_time": draft.start_time,
        "end_time": draft.end_time,
        "status": draft.status,
        "source_ref": draft.source_ref,
    }


def derive_and_upsert(writer, order_row: dict, *, trace_id: str) -> list[dict]:
    """派生 + 整组 UPSERT；返回落库参数行（供读数打印）。重复派生靠唯一键幂等，不删行。"""
    rows = [draft_to_row(d, trace_id) for d in ops_trace.derive_order_spans(order_row)]
    with writer.cursor() as cur:
        for row in rows:
            cur.execute(_UPSERT_SQL, row)
    writer.commit()
    return rows


def derive_run_and_upsert(writer, run_row: dict, step_rows: list[dict]) -> list[dict]:
    """AGENT_RUN 域派生 + UPSERT（P5-3）：父 span 先插、按 span_name 回查 id、子 span 回填 parent_span_id。

    幂等与订单域同法（撞唯一键覆盖）；父 id 回查在 UPSERT 之后进行——重派生时父行 id 不变，
    子行 parent_span_id 覆盖为同一值，不产生漂移。
    """
    drafts = ops_trace.derive_workflow_run_spans(run_row, step_rows)
    trace_id = str(run_row["id"])
    rows: list[dict] = []
    name_to_id: dict[str, int] = {}
    with writer.cursor() as cur:
        for draft in drafts:
            row = draft_to_row(draft, trace_id, trace_kind="AGENT_RUN")
            if draft.parent_span_name:
                row["parent_span_id"] = name_to_id.get(draft.parent_span_name)
            cur.execute(_UPSERT_SQL, row)
            cur.execute("SELECT id FROM ops_trace_span"
                        " WHERE trace_kind = 'AGENT_RUN' AND trace_id = %s AND span_name = %s",
                        (trace_id, draft.span_name))
            hit = cur.fetchone()
            name_to_id[draft.span_name] = hit["id"]
            rows.append(row)
    writer.commit()
    return rows


_RUN_BY_ID_SQL = (
    "SELECT id, run_no, incident_id, order_id, scenario, status, current_step, total_steps,"
    " outcome_code, create_time, update_time FROM ops_workflow_run WHERE id = %(run_id)s"
)
_STEPS_BY_RUN_SQL = (
    "SELECT id, run_id, step_no, action_id, plan_id, execution_id, status, outcome_code,"
    " error_code, create_time, update_time FROM ops_workflow_step"
    " WHERE run_id = %(run_id)s ORDER BY step_no ASC"
)


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s %(message)s")
    ap = argparse.ArgumentParser(description="P5-1/P5-3 trace span 派生（订单域 / Agent run 域；UPSERT 幂等）")
    group = ap.add_mutually_exclusive_group(required=True)
    group.add_argument("--order-sn", help="订单域：订单号（trace_id）")
    group.add_argument("--run-id", type=int, help="Agent run 域：ops_workflow_run.id（trace_id）")
    ap.add_argument("--dry-run", action="store_true", help="只打印将要写入的 span，零写库")
    args = ap.parse_args(argv)

    from app.config import load_settings
    settings = load_settings()
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    reader = db_ops.open_reader(cfg)
    if args.run_id is not None:
        runs = db_ops.scan(reader, _RUN_BY_ID_SQL, {"run_id": args.run_id})
        if not runs:
            print(json.dumps({"run_id": args.run_id, "error": "RUN_NOT_FOUND",
                              "note": "查无该 run——不派生不写库"}, ensure_ascii=False))
            return 2
        steps = db_ops.scan(reader, _STEPS_BY_RUN_SQL, {"run_id": args.run_id})
        drafts = ops_trace.derive_workflow_run_spans(runs[0], steps)
        rows = [draft_to_row(d, str(args.run_id), trace_kind="AGENT_RUN") for d in drafts]
        if args.dry_run:
            # 只读预览：parent 语义为名字（落库时才回填 id），⛔ 不写库
            print(json.dumps({"run_id": args.run_id, "run_no": runs[0]["run_no"],
                              "mode": "dry-run", "spans": rows}, ensure_ascii=False, indent=1, default=str))
            return 0
        writer = db_ops.open_writer(cfg)
        written = derive_run_and_upsert(writer, runs[0], steps)
        print(json.dumps({"run_id": args.run_id, "run_no": runs[0]["run_no"], "mode": "upsert",
                          "written": len(written),
                          "status_summary": {s: sum(1 for r in written if r["status"] == s)
                                             for s in sorted({r["status"] for r in written})}},
                         ensure_ascii=False, indent=1))
        return 0

    orders = db_ops.scan(reader, _ORDER_BY_SN_SQL, {"order_sn": args.order_sn})
    if not orders:
        print(json.dumps({"order_sn": args.order_sn, "error": "ORDER_NOT_FOUND",
                          "note": "查无订单（或已删）——不派生不写库"}, ensure_ascii=False))
        return 2
    order = orders[0]
    drafts = ops_trace.derive_order_spans(order)
    rows = [draft_to_row(d, order["order_sn"]) for d in drafts]
    if args.dry_run:
        # 只读预览：一行一阶段照实打印（含 MISSING/SKIPPED 缺段），⛔ 不写库
        print(json.dumps({"order_sn": order["order_sn"], "order_id": order["id"],
                          "mode": "dry-run", "spans": rows}, ensure_ascii=False, indent=1, default=str))
        return 0
    writer = db_ops.open_writer(cfg)
    written = derive_and_upsert(writer, order, trace_id=order["order_sn"])
    print(json.dumps({"order_sn": order["order_sn"], "order_id": order["id"],
                      "mode": "upsert", "written": len(written),
                      "status_summary": {s: sum(1 for r in written if r["status"] == s)
                                         for s in sorted({r["status"] for r in written})}},
                     ensure_ascii=False, indent=1, default=str))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
