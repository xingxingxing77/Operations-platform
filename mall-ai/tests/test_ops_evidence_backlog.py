# -*- coding: utf-8 -*-
"""证据补偿队列（L1a）判据：历史缺证据 / 跨源证据的可恢复补齐。

对应 `plan1/补课线/L1` §6：「历史缺证据及跨源证据建立可恢复补偿队列，幂等 evidence_key 去重；
归并也触发缺证补齐，pending/failed 可查询和告警。」

覆盖面：
- 幂等入队：evidence_key 唯一 ⇒ 重复入队是 no-op（⛔ 计数翻倍/重复投递）；
- 补齐分派：支付不一致族 + 带 order_sn ⇒ 跨源补证（重查通道）；其余 ⇒ 缺证审计记录
  （⛔ 不给不可重建的历史事件编造证据）；
- 通道不可用 ⇒ attempts+1 留 PENDING 下轮重试，达上限转 FAILED（⛔ 无限重试）；
- 写证据与状态推进同事务（补证半成功即回滚）；队列自身故障进退出码（⛔ exit 0 掩盖）；
- pending/failed 存量可查询。

两档：纯逻辑/假连接档（永远跑）+ 真库档（`MALL_OPS_TEST_MYSQL` 缺省即 skip，安全联锁同 test_ops_detect）。
"""

from __future__ import annotations

import os

import pytest

from app import db_ops
from jobs import ops_detect

# ---------------------------------------------------------------------------
# 纯逻辑档：补齐分派
# ---------------------------------------------------------------------------


def test_decide_backfill_kind_routes_payment_family_to_channel_and_others_to_gap_audit():
    """支付不一致族 + 带 order_sn ⇒ 跨源补证；缺 sn / 其他类型 ⇒ 缺证审计（⛔ 编造证据）。"""
    assert ops_detect.decide_backfill_kind("PAY_ORDER_MISMATCH", "SO-1") == "channel_backfill"
    assert ops_detect.decide_backfill_kind("PAY_AMOUNT_MISMATCH", "  SO-2  ") == "channel_backfill"
    assert ops_detect.decide_backfill_kind("PAY_ORDER_MISMATCH", None) == "gap_audit"
    assert ops_detect.decide_backfill_kind("PAY_ORDER_MISMATCH", "   ") == "gap_audit"
    assert ops_detect.decide_backfill_kind("RETURN_HANDLE_OVERDUE", "SO-3") == "gap_audit"
    assert ops_detect.decide_backfill_kind(None, "SO-4") == "gap_audit"


# ---------------------------------------------------------------------------
# 假连接档：幂等入队 / 事务边界
# ---------------------------------------------------------------------------


class _FakeCursor:
    """记录 execute 并按脚本回放 affected_rows / fetchone；断言 SQL 形状用。"""

    def __init__(self, conn):
        self.conn = conn
        self.executed: list[tuple[str, tuple]] = []
        self.lastrowid = 0

    def fetchall(self):
        return list(self.conn.fetchall_result)

    def execute(self, sql, params=None):
        self.executed.append((sql, params))
        self.conn.executed.append((sql, params))
        if self.conn.fail_on and self.conn.fail_on in sql:
            raise RuntimeError(f"boom:{self.conn.fail_on}")
        self.conn.rowcount = self.conn.script.pop(0) if self.conn.script else 1
        self.lastrowid = 100 + len(self.conn.executed)
        return self.conn.rowcount

    def fetchone(self):
        return self.conn.fetchone_result

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _FakeConn:
    """假写连接：begin/commit/rollback 记账；affected_rows 与 fetchone/fetchall 按脚本回放。"""

    def __init__(self, *, affected_script=None, fetchone_result=None, fail_on=None,
                 fetchall_result=None):
        self.script = list(affected_script or [])
        self.fetchone_result = fetchone_result
        self.fetchall_result = list(fetchall_result or [])
        self.fail_on = fail_on          # SQL 子串命中即抛（模拟通道/语句故障）
        self.executed: list[tuple[str, tuple]] = []
        self.begins = 0
        self.commits = 0
        self.rollbacks = 0
        self.rowcount = 0

    def begin(self):
        self.begins += 1

    def commit(self):
        self.commits += 1

    def rollback(self):
        self.rollbacks += 1

    def cursor(self):
        return _FakeCursor(self)

    def _exec(self, sql, params=None):
        if self.fail_on and self.fail_on in sql:
            raise RuntimeError(f"boom:{self.fail_on}")
        self.executed.append((sql, params))
        self.rowcount = self.script.pop(0) if self.script else 1
        return self.rowcount


def test_enqueue_is_idempotent_on_duplicate_evidence_key():
    """evidence_key 撞键 ⇒ ON DUPLICATE KEY no-op（affected 0）⇒ 返回 False，不重复投递。"""
    conn = _FakeConn(affected_script=[1, 0])
    first = db_ops.enqueue_evidence_backlog(
        conn, evidence_key="gap:7", incident_id=7, kind="gap_audit", source_type=4,
        reference_id="backlog-gap:7", payload={"kind": "gap_audit"})
    second = db_ops.enqueue_evidence_backlog(
        conn, evidence_key="gap:7", incident_id=7, kind="gap_audit", source_type=4,
        reference_id="backlog-gap:7", payload={"kind": "gap_audit"})
    assert first is True and second is False
    assert conn.begins == 2 and conn.commits == 2 and conn.rollbacks == 0
    sql, params = conn.executed[0]
    assert "ON DUPLICATE KEY UPDATE id = id" in sql          # 幂等 no-op 形状
    assert "ops_evidence_backlog" in sql
    assert params[0] == "gap:7" and params[1] == 7


def test_enqueue_failure_rolls_back_and_raises():
    conn = _FakeConn(fail_on="ops_evidence_backlog")
    with pytest.raises(RuntimeError):
        db_ops.enqueue_evidence_backlog(
            conn, evidence_key="gap:7", incident_id=7, kind="gap_audit", source_type=4,
            reference_id="backlog-gap:7", payload={})
    assert conn.begins == 1 and conn.commits == 0 and conn.rollbacks == 1


def test_mark_failed_increments_attempts_and_flips_to_failed_at_cap():
    """失败推进：attempts+1；达上限（5）转 FAILED，未达留 PENDING（⛔ 无限重试）。"""
    conn = _FakeConn(fetchone_result={"status": "PENDING"})
    assert db_ops.mark_evidence_backlog(conn, entry_id=1, ok=False, error="channel-down") == "PENDING"
    conn.fetchone_result = {"status": "FAILED"}
    assert db_ops.mark_evidence_backlog(conn, entry_id=1, ok=False, error="channel-down") == "FAILED"
    sql, params = conn.executed[0]      # 第一次 mark 的第一条语句就是 UPDATE
    assert "attempts + 1 >= %s" in sql and params[1] == db_ops.EVIDENCE_BACKLOG_MAX_ATTEMPTS
    assert "status = IF(attempts + 1 >= %s, 'FAILED', 'PENDING')" in sql


def test_mark_success_sets_done_without_error():
    conn = _FakeConn()
    assert db_ops.mark_evidence_backlog(conn, entry_id=9, ok=True) == "DONE"
    sql, params = conn.executed[0]
    assert "SET status = 'DONE', last_error = NULL" in sql and params == (9,)


# ---------------------------------------------------------------------------
# 假连接档：补齐分派与事务边界
# ---------------------------------------------------------------------------


def _entry(*, entry_id=11, incident_id=7, kind="gap_audit", key="gap:7",
           payload=None, reference_id=None, attempts=0):
    return {"id": entry_id, "evidence_key": key, "incident_id": incident_id, "kind": kind,
            "source_type": 2 if kind == "channel_backfill" else 4,
            "reference_id": reference_id or f"backlog-gap:{incident_id}",
            "payload": payload or {"kind": kind, "queued_at": "2026-10-24T22:00:00"},
            "attempts": attempts}


class _Portal:
    def __init__(self, ok=True, status="TRADE_SUCCESS", amount="99.00"):
        self.ok = ok
        self.status = status
        self.amount = amount
        self.calls: list[tuple[int, str]] = []

    def __call__(self, order_id, order_sn):
        self.calls.append((order_id, order_sn))
        if not self.ok:
            return ops_detect.QueryFact(ok=False, detail="HTTP 503")
        return ops_detect.QueryFact(ok=True, trade_status=self.status, amount=self.amount,
                                    channel="local_stub", queried_at="2026-10-24T22:00:00")


def _sql_calls(conn):
    return [(sql, params) for sql, params in conn.executed]


def test_drain_gap_audit_accepts_json_string_payload():
    """真库 pymysql 把 JSON 列读回字符串：drain 必须自行解码，⛔ 踩 str.get 的 AttributeError。"""
    conn = _FakeConn(fetchone_result={"status": "DONE"})
    outcome, _ = ops_detect._drain_one(
        conn, _entry(kind="gap_audit", payload='{"kind": "gap_audit", "queued_at": "x"}'), _Portal())
    assert outcome == "DONE"


def test_load_backlog_decodes_json_string_payload(monkeypatch):
    rows = [{"id": 1, "evidence_key": "gap:7", "incident_id": 7, "kind": "gap_audit",
             "source_type": 4, "reference_id": "x", "payload": '{"kind": "gap_audit"}', "attempts": 0}]
    monkeypatch.setattr(db_ops, "scan", lambda conn, sql, params: rows)
    got = db_ops.load_evidence_backlog(object())
    assert got[0]["payload"] == {"kind": "gap_audit"}


def test_drain_gap_audit_appends_audit_evidence_and_marks_done():
    """缺证审计：source_type=4 的缺证记录 + DONE（⛔ 编造快照/拿当前状态冒充当时）。"""
    conn = _FakeConn(fetchone_result={"status": "DONE"})
    outcome, _ = ops_detect._drain_one(conn, _entry(kind="gap_audit"), _Portal())
    assert outcome == "DONE"
    evidence_inserts = [(s, p) for s, p in _sql_calls(conn) if "ops_incident_evidence" in s]
    assert len(evidence_inserts) == 1
    _, params = evidence_inserts[0]
    assert params[1] == 4 and params[2] == "backlog-gap:7"      # AUDIT + 缺证引用
    assert "incident_without_evidence" in params[3]
    updates = [(s, p) for s, p in _sql_calls(conn) if "ops_evidence_backlog" in s and "UPDATE" in s]
    assert updates and "SET status = 'DONE'" in updates[0][0]


def test_drain_channel_backfill_success_writes_real_channel_evidence():
    """跨源补证：通道重查成功 ⇒ EXTERNAL_API 证据（带 backfill 标记与 evidence_key）+ DONE。"""
    conn = _FakeConn(fetchone_result={"status": "DONE"})
    portal = _Portal(ok=True)
    entry = _entry(kind="channel_backfill", key="channel:7:SO-7",
                   payload={"kind": "channel_backfill", "order_id": 7, "order_sn": "SO-7"})
    outcome, _ = ops_detect._drain_one(conn, entry, portal)
    assert outcome == "DONE" and portal.calls == [(7, "SO-7")]
    _, params = [(s, p) for s, p in _sql_calls(conn) if "ops_incident_evidence" in s][0]
    assert params[1] == 2                                        # EXTERNAL_API
    assert "active-query?orderSn=SO-7" in params[2]
    assert '"backfill": true' in params[3] and "channel:7:SO-7" in params[3]
    assert '"trade_status": "TRADE_SUCCESS"' in params[3]


def test_drain_channel_unavailable_retries_without_evidence_and_bumps_attempts():
    """通道不可用：attempts+1 留 PENDING（写零证据——读不到 ≠ 没有回调），达上限转 FAILED。"""
    conn = _FakeConn(fetchone_result={"status": "PENDING"})
    entry = _entry(kind="channel_backfill", key="channel:7:SO-7",
                   payload={"kind": "channel_backfill", "order_id": 7, "order_sn": "SO-7"})
    outcome, note = ops_detect._drain_one(conn, entry, _Portal(ok=False))
    assert outcome == "RETRIED" and "503" in note
    assert not any("ops_incident_evidence" in s for s, _ in _sql_calls(conn))   # ⛔ 造证据
    mark_sql = [(s, p) for s, p in _sql_calls(conn) if "ops_evidence_backlog" in s and "UPDATE" in s]
    assert mark_sql and "attempts + 1" in mark_sql[0][0]
    # 达上限同一路径转 FAILED
    conn.fetchone_result = {"status": "FAILED"}
    outcome, _ = ops_detect._drain_one(conn, entry, _Portal(ok=False))
    assert outcome == "FAILED_NOW"


def test_drain_channel_payload_incomplete_fails_without_querying():
    """payload 缺 order_id/order_sn ⇒ 不发查询直接失败推进（⛔ 拿残缺上下文盲查）。"""
    conn = _FakeConn(fetchone_result={"status": "FAILED"})
    portal = _Portal(ok=True)
    entry = _entry(kind="channel_backfill", payload={"kind": "channel_backfill"})
    outcome, note = ops_detect._drain_one(conn, entry, portal)
    assert outcome == "FAILED_NOW" and portal.calls == []
    assert "order_id" in note


def test_drain_evidence_write_failure_rolls_back_without_marking_done():
    """补证半成功即回滚：证据写失败 ⇒ rollback（无 commit），异常向上由补偿循环推进 attempts。"""
    conn = _FakeConn(fail_on="ops_incident_evidence")
    with pytest.raises(RuntimeError):
        ops_detect._drain_one(conn, _entry(kind="gap_audit"), _Portal())
    assert conn.rollbacks == 1 and conn.commits == 0


def test_compensate_loop_marks_attempt_when_drain_raises():
    """_drain_one 抛异常（非通道类故障）⇒ 补偿循环用独立短事务推进 attempts（⛔ 吞掉不管）。"""
    conn = _FakeConn(fetchone_result={"status": "PENDING"})
    reader = _FakeConn()
    br = ops_detect.BacklogReport()
    monkey_entries = [_entry(kind="gap_audit")]

    import app.db_ops as db_ops_mod
    original_load, original_mark = db_ops_mod.load_evidence_backlog, db_ops_mod.mark_evidence_backlog
    original_drain = ops_detect._drain_one
    db_ops_mod.load_evidence_backlog = lambda c, limit=20: monkey_entries

    def raising_drain(writer, entry, portal):
        raise RuntimeError("db-down-mid-drain")

    ops_detect._drain_one = raising_drain
    try:
        ops_detect.compensate_evidence_backlog(reader, conn, _Portal(ok=True), br)
    finally:
        db_ops_mod.load_evidence_backlog, db_ops_mod.mark_evidence_backlog = original_load, original_mark
        ops_detect._drain_one = original_drain
    assert br.retried == 1 and br.done == 0
    mark_sql = [(s, p) for s, p in conn.executed if "ops_evidence_backlog" in s and "UPDATE" in s]
    assert mark_sql and "db-down-mid-drain" in str(mark_sql[0][1][0])   # 原错误进 last_error


def test_compensate_reports_failed_status_when_queue_io_fails():
    """队列读写自身故障 ⇒ status=failed（failed_exit_code 非零，⛔ exit 0 掩盖）。"""
    conn = _FakeConn()
    reader = _FakeConn()
    br = ops_detect.BacklogReport()
    import app.db_ops as db_ops_mod
    original = db_ops_mod.find_incidents_without_evidence

    def boom(*a, **kw):
        raise RuntimeError("reader-down")

    db_ops_mod.find_incidents_without_evidence = boom
    try:
        ops_detect.compensate_evidence_backlog(reader, conn, _Portal(ok=True), br)
    finally:
        db_ops_mod.find_incidents_without_evidence = original
    assert br.status == "failed" and "RuntimeError" in br.note
    assert ops_detect.failed_exit_code(
        ops_detect.Report(backlog=br)) == 1


def test_failed_exit_code_ignores_healthy_backlog():
    """队列健康（无 failed 存量、自身 ok）不拖累退出码。"""
    report = ops_detect.Report(backlog=ops_detect.BacklogReport(
        enqueued=2, done=2, pending=0, failed=0, status="ok"))
    assert ops_detect.failed_exit_code(report) == 0


def test_backlog_status_shape_from_rows():
    """存量读数形状：GROUP BY 行 → {pending, failed, done, oldest_pending}。"""
    conn = _FakeConn()
    import app.db_ops as db_ops_mod
    rows = [{"status": "PENDING", "n": 3, "oldest": "2026-10-24 20:00:00"},
            {"status": "FAILED", "n": 1, "oldest": None}]
    original_scan = db_ops_mod.scan
    db_ops_mod.scan = lambda c, sql, params: rows
    try:
        status = db_ops_mod.evidence_backlog_status(conn)
    finally:
        db_ops_mod.scan = original_scan
    assert status == {"pending": 3, "failed": 1, "done": 0,
                      "oldest_pending": "2026-10-24 20:00:00"}


# ---------------------------------------------------------------------------
# 真库档（MALL_OPS_TEST_MYSQL；缺省 skip）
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


@pytest.fixture()
def live():
    cfg = _live_config()
    reader = db_ops.open_reader(cfg)
    writer = db_ops.open_writer(cfg)
    made = {"incidents": [], "backlog_keys": []}
    yield reader, writer, made
    try:
        with writer.cursor() as cur:
            for iid in made["incidents"]:
                cur.execute("DELETE FROM ops_incident_evidence WHERE incident_id = %s", (iid,))
            cur.execute("DELETE FROM ops_evidence_backlog WHERE evidence_key LIKE 'test-l1a-%'")
            for iid in made["incidents"]:
                cur.execute("DELETE FROM ops_incident WHERE id = %s", (iid,))
    finally:
        reader.close()
        writer.close()


def test_live_enqueue_idempotent_and_status_queryable(live):
    """真库：同一 evidence_key 入队两次只落一行；status 读数反映 pending。"""
    reader, writer, made = live
    key = "test-l1a-idem-1"
    made["backlog_keys"].append(key)
    with writer.cursor() as cur:
        cur.execute("INSERT INTO ops_incident (incident_no, fingerprint, type, severity, title)"
                    " VALUES ('test-l1a-1', 'test-l1a-fp-1', 'PAY_ORDER_MISMATCH', 2, 'IT')")
        iid = cur.lastrowid
    made["incidents"].append(iid)
    first = db_ops.enqueue_evidence_backlog(
        writer, evidence_key=key, incident_id=iid, kind="gap_audit", source_type=4,
        reference_id=f"backlog-gap:{iid}", payload={"kind": "gap_audit"})
    second = db_ops.enqueue_evidence_backlog(
        writer, evidence_key=key, incident_id=iid, kind="gap_audit", source_type=4,
        reference_id=f"backlog-gap:{iid}", payload={"kind": "gap_audit"})
    assert first is True and second is False
    with writer.cursor() as cur:
        cur.execute("SELECT COUNT(*) AS n FROM ops_evidence_backlog WHERE evidence_key = %s", (key,))
        assert cur.fetchone()["n"] == 1
    status = db_ops.evidence_backlog_status(writer)
    assert status["pending"] >= 1


def test_live_drain_backfills_channel_evidence_and_gap_audit(live):
    """真库端到端：缺证事件入队 → 补齐。支付族走通道重查（EXTERNAL_API）；
    其他类型落 AUDIT 缺证记录；两条都 DONE，重复 drain 不再产证据（幂等收口）。"""
    reader, writer, made = live
    with writer.cursor() as cur:
        cur.execute("INSERT INTO ops_incident (incident_no, fingerprint, type, severity,"
                    " title, order_id, order_sn)"
                    " VALUES ('test-l1a-2', 'test-l1a-fp-2', 'PAY_ORDER_MISMATCH', 2,"
                    " 'IT-缺通道读数', 900001, 'TEST-L1A-SO-2')")
        iid_pay = cur.lastrowid
        cur.execute("INSERT INTO ops_incident (incident_no, fingerprint, type, severity, title)"
                    " VALUES ('test-l1a-3', 'test-l1a-fp-3', 'RETURN_HANDLE_OVERDUE', 2, 'IT-历史缺证')")
        iid_hist = cur.lastrowid
    made["incidents"].extend([iid_pay, iid_hist])

    br = ops_detect.BacklogReport()
    ops_detect.compensate_evidence_backlog(
        reader, writer, _Portal(ok=True), br)
    assert br.enqueued >= 2 and br.done >= 2
    with writer.cursor() as cur:
        cur.execute("SELECT source_type, COUNT(*) AS n FROM ops_incident_evidence"
                    " WHERE incident_id IN (%s, %s) GROUP BY source_type", (iid_pay, iid_hist))
        shapes = {r["source_type"]: r["n"] for r in cur.fetchall()}
        assert shapes.get(2, 0) >= 1, "支付族必须补到 EXTERNAL_API 通道证据"
        assert shapes.get(4, 0) >= 1, "历史事件必须落 AUDIT 缺证记录"
        cur.execute("SELECT status, COUNT(*) AS n FROM ops_evidence_backlog"
                    " WHERE evidence_key LIKE 'gap:%' AND incident_id IN (%s, %s)"
                    " GROUP BY status", (iid_pay, iid_hist))
        assert all(r["status"] == "DONE" for r in cur.fetchall())
    # 幂等收口：再跑一轮，同事件不再入队（DONE 后 gap 扫描仍会命中"无证据"为假——已有证据）
    br2 = ops_detect.BacklogReport()
    ops_detect.compensate_evidence_backlog(reader, writer, _Portal(ok=True), br2)
    with writer.cursor() as cur:
        cur.execute("SELECT COUNT(*) AS n FROM ops_incident_evidence WHERE incident_id = %s",
                    (iid_pay,))
        assert cur.fetchone()["n"] == 1, "重复 drain 不得翻倍证据"
