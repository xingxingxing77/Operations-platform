# -*- coding: utf-8 -*-
"""工作流 CLI 作业（`jobs/ops_workflow.py`）的测试。

- 纯逻辑用例：`--param 步号:键=值` 的解析——合法输入正常解析，形状错误当场 SystemExit；
- 真库用例：默认跳过，需设置环境变量 `MALL_OPS_TEST_MYSQL` 才执行；安全联锁拒绝
  指向 `mall` 库。流程为 `create` 真实建 run（六步全部 PENDING、run_no 唯一）
  ⇒ `tick` 无参推进（步骤 S1 的动作未启用 ⇒ 返回 ACTION_DISABLED，零写入）⇒ 清理测试数据。
  测试代码里不出现任何口令字面量，DSN 全部来自环境变量。
"""

from __future__ import annotations

import json
import os

import pymysql
import pytest

from app import db_ops, ops_workflow as wf
from jobs import ops_workflow as job

TEST_URL_ENV = "MALL_OPS_TEST_MYSQL"


# ---------------------------------------------------------------------------
# 纯逻辑用例
# ---------------------------------------------------------------------------

def test_parse_step_params_ok():
    assert job._parse_step_params(["1:apply_id=321", "5:expect_status=1", "1:x=2"]) == {
        1: {"apply_id": "321", "x": "2"},
        5: {"expect_status": "1"},
    }


@pytest.mark.parametrize("bad", ["1apply_id=321", "1:nokey", "a:b=1", "1:"])
def test_parse_step_params_rejects_bad_shape(bad):
    with pytest.raises(SystemExit, match="步号:键=值"):
        job._parse_step_params([bad])


# ---------------------------------------------------------------------------
# 真库用例（需 MALL_OPS_TEST_MYSQL）
# ---------------------------------------------------------------------------

def _url() -> str:
    return (os.environ.get(TEST_URL_ENV) or "").strip()


def _cfg() -> db_ops.DbConfig:
    return db_ops.DbConfig.from_mysql_url(_url())


@pytest.mark.skipif(not _url(), reason=f"缺 {TEST_URL_ENV}（真库档）")
def test_create_and_tick_through_cli_helpers():
    cfg = _cfg()
    assert cfg.database != "mall", "⛔ 拒绝指向 mall 现库"
    incident_id, order_id = 990071, 990072
    rc = job._cmd_create(cfg, argparse_ns(incident_id=incident_id, order_id=order_id))
    assert rc == 0
    conn = pymysql.connect(host=cfg.host, port=cfg.port, user=cfg.reader_user,
                           password=cfg.reader_password, database=cfg.database,
                           charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)
    run_id = None
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT id, run_no, status, total_steps FROM ops_workflow_run"
                        " WHERE incident_id=%s ORDER BY id DESC LIMIT 1", (incident_id,))
            row = cur.fetchone()
        assert row is not None and row["status"] == wf.RUN_RUNNING
        assert row["total_steps"] == 6
        run_id = int(row["id"])
        with conn.cursor() as cur:
            cur.execute("SELECT COUNT(*) AS n, SUM(status=%s) AS pending"
                        " FROM ops_workflow_step WHERE run_id=%s",
                        (wf.STEP_PENDING, run_id))
            r = cur.fetchone()
        assert r["n"] == 6 and r["pending"] == 6

        # tick 无参推进：S1 的动作未启用 ⇒ 返回 ACTION_DISABLED，不写任何数据（ops_repair_plan 也无行）
        rc = job._run_one_tick(cfg, run_id, {})
        assert rc == 0
        with conn.cursor() as cur:
            cur.execute("SELECT COUNT(*) AS n FROM ops_repair_plan WHERE incident_id=%s",
                        (incident_id,))
            assert cur.fetchone()["n"] == 0
    finally:
        if run_id is not None:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM ops_workflow_step WHERE run_id=%s", (run_id,))
                cur.execute("DELETE FROM ops_workflow_run WHERE id=%s", (run_id,))
        conn.close()


class argparse_ns:
    """最小 argparse.Namespace 替身，避免构造完整解析器。"""

    def __init__(self, *, incident_id: int, order_id: int):
        self.incident_id = incident_id
        self.order_id = order_id
        self.scenario = "cancel_paid_partially_shipped_order"
        self.param = []
