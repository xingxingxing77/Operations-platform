# -*- coding: utf-8 -*-
"""检测器（jobs/ops_detect）测试：规则注册表完整性、三分流判定、指纹、配置装载与真库写入行为。

两档设计：

- **纯逻辑档**（永远跑）：注册表完整性 / 冻结的规则 id 清单 / 三分流判定 / 指纹 / 配置装载 /
  `scan` 的 SELECT-only 守卫。不连任何外部依赖。
- **真库档**（`MALL_OPS_TEST_MYSQL` 缺省即 skip）：A1 扫描命中 / 三分流落库与首批证据 /
  重复扫归并 detect_count+1 / 并发归并（两线程同指纹 ⇒ 唯一键兜底单行）/
  金额不一致建 Critical / ESCALATED(5) 占坑只归并不新建 / 终态后可再建。

真库档只认 `MALL_OPS_TEST_MYSQL`（`mysql://user:pw@host:port/db`），且安全联锁拒绝指向
`mall` 库的 DSN（那是评测事实源，测试禁止写它）。临时库由 `.qoder-tmp/m3/ops_testdb.sh` 起一枚
`mysql:8.0` 容器灌 `mall.sql` + `upgrade-ops-tables.sql`（零 DROP、幂等）得到。
每条用例在 teardown 删净自造行（事件/证据/订单），保证多次复跑不互相污染。

关键守卫另有对照说明（另行操作时验证，不在本文件内自动执行）：
摘掉 upsert 的 1062 归并分支 ⇒ 重复扫/并发两条用例失败；`ACTIVE_STATUSES` 去掉 5 ⇒ ESCALATED 那条失败；
`classify` 金额比较取反 ⇒ 三分流那条失败；在临时库上 `DROP INDEX uk_ops_incident_fp_active`（做完还原）
⇒ 并发那条出现双行失败。
"""

from __future__ import annotations

import datetime as dt
import os
import threading
import time

import pytest

from app import db_ops, ops_actions, ops_rules
from app.config import parse_config
from jobs import ops_detect

# ---------------------------------------------------------------------------
# 纯逻辑档
# ---------------------------------------------------------------------------

#: 冻结的规则 id 清单（注册表必须与之一致：A1/A2/A4/A5/A6/B3/B4/C1/C2/C4/D1/D3/D5/D6/E1/E2；
#: 2026-10-18 新增 B6 后由 16 格变 17 格）
FROZEN_RULE_IDS = {
    "A1", "A2", "A4", "A5", "A6", "B3", "B4", "B6", "C1", "C2", "C4",
    "D1", "D3", "D5", "D6", "E1", "E2",
    # P4-1（2026-11-21）：A7 下单幂等（SETNX 守卫失效面）/ A8 发货超期（矩阵 A-6 只读告警）/
    # E3 死信积压（RabbitMQ 管理口只读探）。加规则 = 决策：动这里必须连着 impl_ref/评测覆盖一起改。
    "A7", "A8", "E3",
    # C-P3（2026-12-09）：admin 指标窗口规则。
    "M1", "M2", "M3",
    # R-P8（2026-12-15）：Redis 内存占比告警。
    "M4",
}

#: ops_reader 的授权表清单（基础十一张 + 2026-10-19 扩授权的 sms_coupon_history/ums_member/
#: ums_integration_change_history 三张）—— 规则的 SELECT 只能落在这些表上；
#: 引用未授权表必须走 needs_grant 声明，而不是运行时硬撞 MySQL 1142 权限错误。
GRANTED_TABLES = {
    "ops_incident", "ops_incident_evidence", "ops_diagnosis_run", "ops_fault_injection",
    "oms_order", "oms_order_item", "oms_order_operate_history", "oms_order_return_apply",
    "pms_sku_stock", "pms_es_sync_fail_log", "pms_comment_ai_fail_log",
    # 2026-10-19 扩授权：库存/会员/积分检测规则（C-2/D-3/D-5 对应 SQL）需要这三张表的 SELECT
    "sms_coupon_history", "ums_member", "ums_integration_change_history",
}

VALID_TIERS = {"REUSABLE", "NEEDS-GUARD", "NEEDS-API", "READ-ONLY"}
VALID_SOURCES = {"sql", "http", "metric", "alias", "needs_grant"}


def test_registry_matches_frozen_grid():
    ids = {r.rule_id for r in ops_rules.RULES}
    assert ids == FROZEN_RULE_IDS, f"注册表与冻结清单不一致：缺失 {FROZEN_RULE_IDS - ids}，多出 {ids - FROZEN_RULE_IDS}"
    assert {r.domain for r in ops_rules.RULES} == {"A", "B", "C", "D", "E"}
    assert len(ops_rules.RULES) == len(ids), "rule_id 重复"


def test_b6_matches_scenario_c_and_stays_readonly():
    """B6：场景「退款成功仍挂处理中」的只读检测规则。

    源码事实：`markRefundSuccessOnce` 只 SET `refund_status=1`
    （PortalPaymentDao.xml），`apply.status`/`handle_time` 没有任何代码推进
    ⇒ 该异常组合真实可现。申请单的关闭动作是 close_refund_request（审批链）的职责，
    本规则不带执行权（tier=READ-ONLY / repairable=False / risk 0）。
    """
    rule = ops_rules.RULES_BY_ID["B6"]
    assert rule.domain == "B" and rule.incident_type == "REFUND_DONE_STILL_PROCESSING"
    sql = rule.sql or ""
    for frag in ("refund_status = 1", "status = 1", "handle_time IS NULL"):
        assert frag in sql, f"B6 的 SQL 缺场景 C 异常组合列：{frag}"
    assert rule.tier == "READ-ONLY" and rule.repairable is False
    assert rule.risk_level == 0 and rule.verdict == "detect"
    assert "close_refund_request" in rule.impl_ref, "收口动作名必须写进 impl_ref（可寻址）"


def test_b6_fingerprint_uses_apply_id():
    fp = ops_rules.fingerprint(ops_rules.RULES_BY_ID["B6"], {"id": 77})
    assert fp == "B6:77:oms_order_return_apply"


def test_registry_fields_complete_and_sql_is_readonly():
    import re
    for rule in ops_rules.RULES:
        assert rule.incident_type, f"{rule.rule_id} 缺 incident_type"
        assert 1 <= rule.severity <= 4, f"{rule.rule_id} severity 越界"
        assert rule.tier in VALID_TIERS, f"{rule.rule_id} tier 非四档词表：{rule.tier}"
        assert 0 <= rule.risk_level <= 3, f"{rule.rule_id} risk_level 越界"
        assert rule.impl_ref, f"{rule.rule_id} 缺 impl_ref（卡判据①：⛔ 无 impl_ref 不许进注册表）"
        assert rule.source in VALID_SOURCES, f"{rule.rule_id} source 未知：{rule.source}"
        assert rule.key_field, f"{rule.rule_id} 缺 key_field（指纹第二段）"
        if rule.source == "sql":
            sql = rule.sql or ""
            head = sql.lstrip().upper()
            assert head.startswith("SELECT"), f"{rule.rule_id} 的 SQL 不是只读 SELECT"
            for bad in ("INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "CREATE"):
                assert not re.search(rf"\b{bad}\b", sql.upper()), \
                    f"{rule.rule_id} 的 SQL 出现写/DDL 关键词 {bad}"
            placeholders = set()
            rest = sql
            while "%(" in rest:
                rest = rest.split("%(", 1)[1]
                name, rest = rest.split(")", 1)
                placeholders.add(name)
            assert placeholders == set(rule.params), \
                f"{rule.rule_id} 占位符 {placeholders} 与 params {rule.params} 不一致"
            tables = set(re.findall(r"(?:FROM|JOIN)\s+([a-z_][a-z0-9_]*)", sql))
            off = tables - GRANTED_TABLES
            assert not off, f"{rule.rule_id} 引用了未授权表 {off}（应登记 needs_grant 而不是硬闯 1142）"
        else:
            assert rule.sql is None, f"{rule.rule_id} 非 sql 源不应带 SQL"


def test_needs_grant_and_alias_are_frozen():
    needs_grant = {r.rule_id for r in ops_rules.RULES if r.source == "needs_grant"}
    # 2026-10-19：三表 SELECT 授权已扩 ⇒ C2 改走 http 对账口、D3/D5 落 SQL，needs_grant 档清空。
    # 若撤销这三条授权（REVOKE），对应规则必须退回 needs_grant。
    assert needs_grant == set()
    aliases = {r.rule_id: r.alias_of for r in ops_rules.RULES if r.source == "alias"}
    assert aliases == {"E2": "A6"}, "E2（取消消息未消费）= A6 扫描兜底，08 E-2 自述经 A-3"


def test_c1_is_repairable_now_that_the_write_face_is_enabled():
    """C1 现在是可修复档：它的执行修复口 `reconcile_stock_lock_ledger` 已实现并启用（2026-10-17 决定）。

    翻档的前提必须在本用例里同时钉住（否则「可起草修复」会漂成没有写口的空档）：
    ① 注册表里 `reconcile_stock_lock_ledger` 现读 `enabled=true`；
    ② 证据行（sku 98/102）仍由写口在 SQL 里硬拒 —— 放开 repairable 时不许连带放开这两行历史证据。
    """
    rule = ops_rules.RULES_BY_ID["C1"]
    action = ops_actions.action_status("reconcile_stock_lock_ledger")
    assert action is not None, "C1 的修复写口未在注册表里登记"
    assert action.get("enabled") is True, "前提不成立：修复写口未启用 ⇒ 不得翻 repairable"
    assert rule.repairable is True, "D104-6：写口已启用 ⇒ C1 必须可起草修复（⛔ 退回只看得见）"
    assert rule.tier == "REUSABLE", "tier 与 repairable 同口径：有可执行写口 = REUSABLE"
    import re
    lock_rule = str(action.get("lock_rule") or "")
    assert re.search(r"NOT\s+IN\s*\(\s*98\s*,\s*102\s*\)", lock_rule), \
        "证据行 98/102 的硬拒丢了 —— 翻档 ⛔ 顺带放开一手证据行"


def test_repairable_is_exactly_the_reusable_tier():
    """档位不变式：repairable ⇔ tier == REUSABLE；「READ-ONLY 却可修复」与「REUSABLE 却不可修复」两种漂移都不允许。"""
    drift = [(r.rule_id, r.tier, r.repairable) for r in ops_rules.RULES
             if r.repairable != (r.tier == "REUSABLE")]
    assert not drift, f"tier/repairable 不同口径：{drift}"


def test_classify_three_way_and_edges():
    c = ops_detect.classify
    v = c("TRADE_SUCCESS", "99.00", "99.00")
    assert (v.kind, v.incident_type, v.severity) == ("anomaly", "PAY_ORDER_MISMATCH", 2)
    v = c("TRADE_SUCCESS", "98.99", "99.00")
    assert (v.kind, v.incident_type, v.severity) == ("anomaly", "PAY_AMOUNT_MISMATCH", 1)
    assert c("WAIT_BUYER_PAY", "99.00", "99.00").kind == "normal"
    assert c("TRADE_CLOSED", "99.00", "99.00").kind == "normal"
    assert c("TRADE_FINISHED", "99.00", "99.00").kind == "unknown"
    assert c("TRADE_SUCCESS", None, "99.00").kind == "unknown"
    assert c("TRADE_SUCCESS", "not-a-number", "99.00").kind == "unknown"
    assert c("TRADE_SUCCESS", "99.00", None).kind == "unknown"


def test_fingerprint_shape_uses_primary_key():
    row = {"id": 1024}
    fp = ops_rules.fingerprint(ops_rules.RULES_BY_ID["A1"], row)
    assert fp == "A1:1024:oms_order"
    c1 = ops_rules.fingerprint(ops_rules.RULES_BY_ID["C1"], {"skuId": 98})
    assert c1 == "C1:98:pms_sku_stock"


class _FakeConn:
    """只给 scan 的守卫挡箭用：真连接不会被触达。"""

    def cursor(self):  # pragma: no cover - 不应发生
        raise AssertionError("非 SELECT 输入必须死在守卫上，不该碰连接")


def test_scan_refuses_non_select():
    fake = _FakeConn()
    with pytest.raises(ValueError):
        db_ops.scan(fake, "UPDATE oms_order SET status = 1", {})


def test_config_ops_keys_parse_with_defaults():
    yaml_text = (
        "mall:\n"
        "  ai:\n"
        "    llm:\n"
        "      base-url: http://llm.invalid/v1\n"
        "      model: m\n"
        "    portal:\n"
        "      base-url: http://portal.invalid\n"
        "  ops:\n"
        "    detect:\n"
        "      grace-minutes: 45\n"
    )
    env = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}
    s = parse_config(yaml_text, env=env)
    assert s.ops_detect_grace_minutes == 45
    assert s.ops_detect_batch == 200
    assert s.ops_detect_timeout_minutes == 120  # 与 oms_order_setting.normal_order_overtime 现读相等
    assert s.ops_detect_low_stock_threshold == 10
    assert s.ops_db_host == "127.0.0.1" and s.ops_db_port == 3307 and s.ops_db_name == "mall"


# ---------------------------------------------------------------------------
# 真库档
# ---------------------------------------------------------------------------

TEST_URL_ENV = "MALL_OPS_TEST_MYSQL"


def _live_config() -> db_ops.DbConfig:
    url = os.environ.get(TEST_URL_ENV, "").strip()
    if not url:
        pytest.skip(f"未提供 {TEST_URL_ENV}（真库档只在临时容器上跑；见 .qoder-tmp/m3/ops_testdb.sh）")
    cfg = db_ops.DbConfig.from_mysql_url(url)
    assert ("test" in cfg.database) or cfg.database.endswith("_it"), \
        f"拒绝对非测试库跑真库档：{cfg.database}"
    return cfg


@pytest.fixture(scope="module")
def live_cfg():
    return _live_config()


@pytest.fixture()
def live(live_cfg):
    """reader/writer 一对 + `made` 记录清单（teardown 删净本用例自造的事件/证据/订单）。"""
    reader = db_ops.open_reader(live_cfg)
    writer = db_ops.open_writer(live_cfg)
    made = {"orders": [], "fps": []}
    yield reader, writer, made
    try:
        for oid in made["orders"]:
            made["fps"].append(f"A1:{oid}:oms_order")
        with writer.cursor() as cur:
            for fp in made["fps"]:
                cur.execute("SELECT id FROM ops_incident WHERE fingerprint = %s", (fp,))
                ids = [r["id"] for r in cur.fetchall()]
                for iid in ids:
                    cur.execute("DELETE FROM ops_incident_evidence WHERE incident_id = %s", (iid,))
                cur.execute("DELETE FROM ops_incident WHERE fingerprint = %s", (fp,))
            for oid in made["orders"]:
                cur.execute("DELETE FROM oms_order WHERE id = %s", (oid,))
    finally:
        reader.close()
        writer.close()


_NONCE = f"{int(time.time()) % 10_000_000:07d}"


def _new_sn(tag: str) -> str:
    return f"MO-M3A-{_NONCE}-{tag}"


def _insert_order(writer, made, *, sn: str, status: int = 0, pay_type: int = 1,
                  pay_amount: str = "99.00", hours_ago: int = 2, order_type: int = 0,
                  delete_status: int = 0) -> int:
    with writer.cursor() as cur:
        cur.execute(
            "INSERT INTO oms_order (member_id, order_sn, create_time, total_amount, pay_amount,"
            " pay_type, status, order_type, delete_status, receiver_name, receiver_phone)"
            " VALUES (1, %s, NOW() - INTERVAL %s HOUR, %s, %s, %s, %s, %s, %s, 'MO-M3A', '1')",
            (sn, hours_ago, pay_amount, pay_amount, pay_type, status, order_type, delete_status))
        oid = cur.lastrowid
    made["orders"].append(oid)
    return oid


def _incident_rows(conn, fingerprint: str) -> list[dict]:
    with conn.cursor() as cur:
        cur.execute("SELECT id, status, detect_count, type, severity, order_id FROM ops_incident"
                    " WHERE fingerprint = %s ORDER BY id", (fingerprint,))
        return list(cur.fetchall())


def _evidence_count(conn, incident_id: int) -> int:
    with conn.cursor() as cur:
        cur.execute("SELECT COUNT(*) AS n FROM ops_incident_evidence WHERE incident_id = %s",
                    (incident_id,))
        return cur.fetchone()["n"]


class _StubPortal:
    """伪查单通道：按 orderSn 返回预置事实（同 B1 形状）。"""

    def __init__(self, by_sn: dict[str, ops_detect.QueryFact]):
        self.by_sn = by_sn
        self.calls = 0

    def __call__(self, order_id: int, order_sn: str) -> ops_detect.QueryFact:
        self.calls += 1
        return self.by_sn.get(
            order_sn,
            ops_detect.QueryFact(ok=False, detail="stub 无此单（失败关闭）"))


def _fact(status: str, amount: str, *, ok: bool = True) -> ops_detect.QueryFact:
    return ops_detect.QueryFact(ok=ok, trade_status=status, amount=amount,
                                channel="local_stub",
                                queried_at=dt.datetime.now().isoformat(timespec="seconds"))


def _params(grace: int = 30, timeout: int = 120, batch: int = 500, **kw) -> dict:
    base = {"grace": grace, "timeout": timeout, "batch": batch,
            "overdue_days": 3, "unknown_hours": 24, "threshold": 10}
    base.update(kw)
    return base


def test_a1_scan_hit(live):
    reader, writer, made = live
    sn = _new_sn("scan")
    oid = _insert_order(writer, made, sn=sn)
    rows = db_ops.scan(reader, ops_rules.RULES_BY_ID["A1"].sql, _params())
    assert any(r["id"] == oid and r["order_sn"] == sn for r in rows), "A1 必须扫到刚落的分裂单"
    # 同一用例的反向确认：新建的单（未过宽限窗）不得进入扫描集
    sn_new = _new_sn("fresh")
    _insert_order(writer, made, sn=sn_new, hours_ago=0)
    rows2 = db_ops.scan(reader, ops_rules.RULES_BY_ID["A1"].sql, _params())
    assert not any(r["order_sn"] == sn_new for r in rows2), "宽限窗内的单不是异常"


def test_b6_scan_fires_only_on_the_exact_combo(live):
    """B6 真库档：正例命中；「已处理」「已完成」两种情况不误报（反向对照）。"""
    reader, writer, made = live
    sn_hit, sn_neg, sn_other = _new_sn("b6hit"), _new_sn("b6neg"), _new_sn("b6oth")
    try:
        with writer.cursor() as cur:
            cur.execute(
                "INSERT INTO oms_order_return_apply (order_id, order_sn, status, refund_status, handle_time)"
                " VALUES (900001, %s, 1, 1, NULL)", (sn_hit,))
            cur.execute(
                "INSERT INTO oms_order_return_apply (order_id, order_sn, status, refund_status, handle_time)"
                " VALUES (900002, %s, 1, 1, NOW())", (sn_neg,))
            cur.execute(
                "INSERT INTO oms_order_return_apply (order_id, order_sn, status, refund_status, handle_time)"
                " VALUES (900003, %s, 2, 1, NULL)", (sn_other,))
        hits = {r["order_sn"] for r in db_ops.scan(reader, ops_rules.RULES_BY_ID["B6"].sql, _params())}
        assert sn_hit in hits, "B6 必须命中「退款成功仍挂处理中」"
        assert sn_neg not in hits and sn_other not in hits, "阳性对照：已处理/已完成的不得误报"
    finally:
        with writer.cursor() as cur:
            cur.execute("DELETE FROM oms_order_return_apply WHERE order_sn IN (%s,%s,%s)",
                        (sn_hit, sn_neg, sn_other))


def test_split_success_match_creates_incident_with_two_evidence(live):
    reader, writer, made = live
    sn = _new_sn("ok")
    oid = _insert_order(writer, made, sn=sn, pay_amount="99.00")
    portal = _StubPortal({sn: _fact("TRADE_SUCCESS", "99.00")})
    report = ops_detect.run_detection(reader, writer, portal,
                                      rule_ids=["A1"], params=_params())
    rr = report.by_rule("A1")
    assert (rr.scanned, rr.created, rr.merged, rr.normal, rr.unknown, rr.failed) == (1, 1, 0, 0, 0, 0)
    inc = _incident_rows(reader, f"A1:{oid}:oms_order")[0]
    assert (inc["type"], inc["severity"], inc["order_id"]) == ("PAY_ORDER_MISMATCH", 2, oid)
    assert _evidence_count(reader, inc["id"]) == 2, "首批证据 = 扫描读数 + 查单读数"


def test_split_waiting_closed_and_failure_create_nothing(live):
    reader, writer, made = live
    sn_wait = _new_sn("wait")
    sn_closed = _new_sn("closed")
    sn_fail = _new_sn("fail")
    ids = {
        sn_wait: _insert_order(writer, made, sn=sn_wait),
        sn_closed: _insert_order(writer, made, sn=sn_closed),
        sn_fail: _insert_order(writer, made, sn=sn_fail),
    }
    portal = _StubPortal({
        sn_wait: _fact("WAIT_BUYER_PAY", "99.00"),
        sn_closed: _fact("TRADE_CLOSED", "99.00"),
        sn_fail: ops_detect.QueryFact(ok=False, detail="channel unavailable"),
    })
    report = ops_detect.run_detection(reader, writer, portal,
                                      rule_ids=["A1"], params=_params())
    rr = report.by_rule("A1")
    assert rr.scanned == 3 and rr.created == 0 and rr.merged == 0
    assert rr.normal == 2, "等待付款与已关闭都是正常态，零事件"
    assert rr.failed == 1, "查单失败计扫描失败（fail-closed），不建事件"
    for sn, oid in ids.items():
        assert _incident_rows(reader, f"A1:{oid}:oms_order") == [], f"{sn} 不该有事件"


def test_amount_mismatch_creates_critical(live):
    reader, writer, made = live
    sn = _new_sn("amt")
    oid = _insert_order(writer, made, sn=sn, pay_amount="99.00")
    portal = _StubPortal({sn: _fact("TRADE_SUCCESS", "98.99")})
    ops_detect.run_detection(reader, writer, portal, rule_ids=["A1"], params=_params())
    inc = _incident_rows(reader, f"A1:{oid}:oms_order")[0]
    assert (inc["type"], inc["severity"]) == ("PAY_AMOUNT_MISMATCH", 1)


def test_repeat_scan_merges_detect_count(live):
    reader, writer, made = live
    sn = _new_sn("merge")
    oid = _insert_order(writer, made, sn=sn)
    portal = _StubPortal({sn: _fact("TRADE_SUCCESS", "99.00")})
    r1 = ops_detect.run_detection(reader, writer, portal, rule_ids=["A1"], params=_params())
    r2 = ops_detect.run_detection(reader, writer, portal, rule_ids=["A1"], params=_params())
    assert (r1.by_rule("A1").created, r1.by_rule("A1").merged) == (1, 0)
    assert (r2.by_rule("A1").created, r2.by_rule("A1").merged) == (0, 1)
    rows = _incident_rows(reader, f"A1:{oid}:oms_order")
    assert len(rows) == 1 and rows[0]["detect_count"] == 2


def test_concurrent_merge_single_row(live_cfg):
    """两线程同指纹并发 ⇒ fingerprint_active 唯一键兜底只建一行；若在临时库上摘掉该唯一索引，本用例会读出双行并失败。"""
    reader = db_ops.open_reader(live_cfg)
    writer1 = db_ops.open_writer(live_cfg)
    writer2 = db_ops.open_writer(live_cfg)
    fp = f"A1:{_NONCE}777:oms_order"
    barrier = threading.Barrier(2)
    results: list[tuple[int, bool]] = []
    lock = threading.Lock()

    def _worker(conn):
        barrier.wait()
        r = db_ops.upsert_incident(conn, fingerprint=fp, incident_type="PAY_ORDER_MISMATCH",
                                   severity=2, order_id=777, order_sn=None,
                                   title="并发归并判据")
        with lock:
            results.append(r)

    try:
        t1 = threading.Thread(target=_worker, args=(writer1,))
        t2 = threading.Thread(target=_worker, args=(writer2,))
        t1.start(); t2.start(); t1.join(); t2.join()
        rows = _incident_rows(reader, fp)
        assert len(rows) == 1, "唯一键兜底失败：同指纹出现双行"
        assert rows[0]["detect_count"] == 2
        created_flags = sorted(r[1] for r in results)
        assert created_flags == [False, True], "恰一枚 created、一枚 merged"
        merged_side = next(r for r in results if not r[1])
        created_side = next(r for r in results if r[1])
        assert merged_side[0] is None, "合并分支不回查 id（ops_writer 无 SELECT）"
        assert created_side[0] == rows[0]["id"], "建行分支的 id 来自 lastrowid"
    finally:
        with writer1.cursor() as cur:
            cur.execute("SELECT id FROM ops_incident WHERE fingerprint = %s", (fp,))
            ids = [r["id"] for r in cur.fetchall()]
            for iid in ids:
                cur.execute("DELETE FROM ops_incident_evidence WHERE incident_id = %s", (iid,))
            cur.execute("DELETE FROM ops_incident WHERE fingerprint = %s", (fp,))
        reader.close(); writer1.close(); writer2.close()


def test_escalated_occupies_active_slot(live):
    """ESCALATED(5) 计入活动状态集 ⇒ 同指纹再次检出时只归并不新建；若从 ACTIVE_STATUSES 中去掉 5，本用例会失败。"""
    reader, writer, made = live
    fp = f"A1:{_NONCE}888:oms_order"
    made["fps"].append(fp)
    with writer.cursor() as cur:
        cur.execute(
            "INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status,"
            " title, detected_at, last_seen_at, detect_count) VALUES (%s, %s, 'PAY_ORDER_MISMATCH',"
            " 2, 5, '升级中的事件', NOW(), NOW(), 1)",
            (db_ops.new_incident_no(), fp))
    incident_id, created = db_ops.upsert_incident(
        writer, fingerprint=fp, incident_type="PAY_ORDER_MISMATCH", severity=2,
        order_id=888, order_sn=None, title="再检出")
    assert created is False, "ESCALATED 期间同指纹必须归并"
    assert incident_id is None, "合并分支不回查 id（ops_writer 无 SELECT）"
    rows = _incident_rows(reader, fp)
    assert len(rows) == 1 and rows[0]["status"] == 5
    assert rows[0]["detect_count"] == 2


def test_terminal_slot_reopens_for_new_incident(live):
    """转终态（RESOLVED=4）后生成列置 NULL ⇒ 同指纹允许新建。"""
    reader, writer, made = live
    fp = f"A1:{_NONCE}999:oms_order"
    made["fps"].append(fp)
    with writer.cursor() as cur:
        cur.execute(
            "INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status,"
            " title, detected_at, resolved_at, detect_count) VALUES (%s, %s, 'PAY_ORDER_MISMATCH',"
            " 2, 4, '已解决的历史事件', NOW(), NOW(), 1)",
            (db_ops.new_incident_no(), fp))
    incident_id, created = db_ops.upsert_incident(
        writer, fingerprint=fp, incident_type="PAY_ORDER_MISMATCH", severity=2,
        order_id=999, order_sn=None, title="终态后再检出")
    assert created is True, "终态占坑必须释放，允许新建"
    rows = _incident_rows(reader, fp)
    assert len(rows) == 2 and rows[0]["status"] == 4, "历史终态行仍在"
    assert incident_id == rows[1]["id"] != rows[0]["id"], "新事件必须是另一行"


def test_all_sql_rules_execute_on_fixture_db(live):
    """每条 sql 源规则的真实 SQL 必须能在真 schema 上执行（防占位符/表名漂移）。"""
    reader, writer, made = live
    portal = _StubPortal({})  # A1 无单可扫/全按失败关闭走，不影响其它规则
    report = ops_detect.run_detection(reader, writer, portal, params=_params())
    for rule in ops_rules.RULES:
        rr = report.by_rule(rule.rule_id)
        assert rr is not None, f"{rule.rule_id} 无报告"
        if rule.source == "sql":
            assert rr.status == "ok", f"{rule.rule_id} 规则执行失败：{rr.note}"
    # 非 sql 源必须显式可见（alias / needs_grant 不算失败，但要出现在报告里）
    assert report.by_rule("E2").status == "alias"
    assert report.by_rule("C2").status == "needs_grant"


def test_incident_object_hints_map_detector_snapshot_ids():
    """detector 证据快照里的对象 id 要映射成诊断参数（生产 incident 表没有这些列）。"""
    seckill = {"rule": "C2", "row": {"id": 30602, "seckillGoodsId": 30602, "reason": "diff"}}
    assert ops_rules.incident_object_hints("SECKILL_STOCK_MISMATCH", [seckill]) == {
        "seckill_goods_id": 30602}
    # 兼容 JSON 字符串与 snake_case；非正整数不映射
    assert ops_rules.incident_object_hints(
        "SECKILL_STOCK_MISMATCH",
        ['{"rule":"C2","row":{"seckill_goods_id":"30603"}}']) == {"seckill_goods_id": 30603}
    assert ops_rules.incident_object_hints(
        "SECKILL_STOCK_MISMATCH", [{"row": {"seckillGoodsId": 0}}]) == {}

    refund = {"rule": "B3", "row": {"id": 41001, "order_id": 31001, "order_sn": "SO-1"}}
    assert ops_rules.incident_object_hints("REFUND_NOT_INITIATED", [refund]) == {
        "apply_id": 41001, "order_id": 31001, "order_sn": "SO-1"}

    stock = {"rule": "C1", "row": {"id": 98, "sku_code": "SKU-98", "lock_stock": -24}}
    assert ops_rules.incident_object_hints("STOCK_LOCK_LEDGER_MISMATCH", [stock]) == {
        "sku_id": 98}

    # 不相关类型不产生任何参数；坏 payload 静默跳过（不把读不到写成有值）
    assert ops_rules.incident_object_hints("PAY_ORDER_MISMATCH", [refund]) == {}
    assert ops_rules.incident_object_hints("REFUND_NOT_INITIATED", ["not-json", None]) == {}
