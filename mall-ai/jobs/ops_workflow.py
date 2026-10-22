# -*- coding: utf-8 -*-
"""跨域运维工作流作业：CLI 入口，创建工作流 run 并逐步推进执行。

三个子命令（数据库连接参数走 `MALL_OPS_*` 环境变量，与 `jobs/ops_diagnose` 同一套）：

  python jobs/ops_workflow.py create --incident-id 88 --order-id 1024 \\
      --scenario cancel_paid_partially_shipped_order \\
      --param 1:apply_id=321 --param 4:sku_id=110 --param 5:expect_status=1
  python jobs/ops_workflow.py tick  --run-id 7
  python jobs/ops_workflow.py tick-all

三条安全边界（与 `ops_workflow_runner` 的约定一致）：
- 每一步仍走各自的审批：本作业只创建计划、观察执行行，从不调用网关执行入口，也从不跳过审批；
- 动作未启用时拒绝执行（fail-closed）：`ACTION_DISABLED` 表示该步停住、等待人工处理；
- 缺少参数时零写入：`PARAMS_MISSING` 表示一行计划都不写，先报缺哪些参数再补齐。

`tick-all` 对所有 `status IN (1, 2)` 的 run 各推进一步，用于自动恢复扫描接入心跳之前的人工兜底。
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
    """把 `--param 步号:键=值`（可重复）解析成 `{步号: {键: 值}}`；格式不对当场报错退出。"""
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
        # 退出码：RUN_DONE/RUN_BLOCKED/TERMINAL 是正常收敛返回 0；受理类推进也返回 0；非零只留给异常情况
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
        _parse_step_params(args.param)   # create run 本身不消费参数，这一步只做格式校验防止传错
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
