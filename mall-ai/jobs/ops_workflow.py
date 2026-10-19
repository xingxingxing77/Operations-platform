# -*- coding: utf-8 -*-
"""M12 跨域工作流作业（MO-M12wf-6 · jobs/ops_workflow）：CLI 入口 = 建 run / 推 tick。

三个子命令（DSN 走 `MALL_OPS_*` 环境变量，与 `jobs/ops_diagnose` 同一套）：

  python jobs/ops_workflow.py create --incident-id 88 --order-id 1024 \\
      --scenario cancel_paid_partially_shipped_order \\
      --param 1:apply_id=321 --param 4:sku_id=110 --param 5:expect_status=1
  python jobs/ops_workflow.py tick  --run-id 7
  python jobs/ops_workflow.py tick-all

🔴 三条铁律（承 `ops_workflow_runner`，在此重申）：
- **每步仍走自己的审批**：本作业只「建计划 + 观察执行行」，⛔ 从不调网关执行口、⛔ 从不跳过审批；
- **未启用动作 fail-closed**：`ACTION_DISABLED` ⇒ 该步停住等人（S1 通道未验 / S3 禁改分 / S6 = L3）；
- **缺参数零写**：`PARAMS_MISSING` ⇒ 计划行一行都不落，报缺哪些再补。

`tick-all` = 对所有 `status IN (1,2)` 的 run 各推一步（恢复扫描接进心跳前的手工档）。
"""

from __future__ import annotations

import argparse
import json
import logging
import sys

from app import db_ops, ops_workflow_store as store
from app import ops_workflow_runner as runner

LOGGER = logging.getLogger("mall-ai.ops_workflow")


def _parse_step_params(raw: list[str]) -> dict[int, dict[str, str]]:
    """`--param 步号:键=值`（可重复）⇒ `{步号: {键: 值}}`；形状不对当场死。"""
    out: dict[int, dict[str, str]] = {}
    for one in raw:
        head, _, kv = one.partition(":")
        key, sep, value = kv.partition("=")
        if not head.isdigit() or not sep or not key:
            raise SystemExit(f"--param 形状应为 `步号:键=值`，实际：{one}")
        out.setdefault(int(head), {})[key] = value
    return out


def _cmd_create(cfg: db_ops.DbConfig, args: argparse.Namespace) -> int:
    conn = db_ops.open_writer(cfg)
    try:
        run_id, run_no = store.create_run(
            conn, incident_id=args.incident_id, order_id=args.order_id, scenario=args.scenario)
        print(json.dumps({"run_id": run_id, "run_no": run_no}, ensure_ascii=False))
        LOGGER.info("工作流已建：run_id=%s run_no=%s scenario=%s steps=%d",
                    run_id, run_no, args.scenario, 6)
        return 0
    finally:
        conn.close()


def _run_one_tick(cfg: db_ops.DbConfig, run_id: int,
                  step_params: dict[int, dict[str, str]]) -> int:
    conn = db_ops.open_writer(cfg)
    try:
        out = runner.tick(conn, run_id, step_params)
        print(json.dumps({"run_id": run_id, "kind": out.kind,
                          "step_no": out.step_no, "detail": out.detail}, ensure_ascii=False))
        # 退出码：RUN_DONE/RUN_BLOCKED/TERMINAL = 0（终态即正常收敛）；其余受理类 = 0；⛔ 非零只留给异常
        return 0
    finally:
        conn.close()


def _active_run_ids(conn) -> list[int]:
    with conn.cursor() as cur:
        cur.execute("SELECT id FROM ops_workflow_run WHERE status IN (1, 2) ORDER BY id")
        return [int(r["id"]) for r in cur.fetchall()]


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(description="M12 跨域工作流作业（建 run / 推 tick）")
    sub = parser.add_subparsers(dest="command", required=True)

    p_create = sub.add_parser("create", help="建一个工作流 run（六步全 PENDING）")
    p_create.add_argument("--incident-id", type=int, required=True)
    p_create.add_argument("--order-id", type=int, required=True)
    p_create.add_argument("--scenario", default="cancel_paid_partially_shipped_order")
    p_create.add_argument("--param", action="append", default=[],
                          help="冻结参数 `步号:键=值`（可重复；建 run 时只记账，tick 开步时按契约校验）")

    p_tick = sub.add_parser("tick", help="推进一步（按 next_move 决策）")
    p_tick.add_argument("--run-id", type=int, required=True)
    p_tick.add_argument("--param", action="append", default=[],
                        help="冻结参数 `步号:键=值`（可重复；只对本次 START_STEP 生效）")

    sub.add_parser("tick-all", help="对所有活动 run 各推一步")

    args = parser.parse_args(argv)
    cfg = db_ops.DbConfig.from_env()

    if args.command == "create":
        _parse_step_params(args.param)   # 建 run 本身不消费参数；此处只做形状校验防呆
        return _cmd_create(cfg, args)

    if args.command == "tick":
        step_params = _parse_step_params(args.param)
        return _run_one_tick(cfg, args.run_id, step_params)

    # tick-all
    conn = db_ops.open_writer(cfg)
    try:
        ids = _active_run_ids(conn)
    finally:
        conn.close()
    rc = 0
    for run_id in ids:
        LOGGER.info("tick-all：run_id=%s", run_id)
        rc = _run_one_tick(cfg, run_id, {}) or rc
    return rc


if __name__ == "__main__":
    sys.exit(main())
