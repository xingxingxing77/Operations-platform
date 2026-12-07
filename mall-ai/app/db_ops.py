# -*- coding: utf-8 -*-
"""MallOps 检测器的数据库访问层。

两条结构性约束由代码形状保证：
1) 不拼接任意 SQL：扫描用的 SQL 全部来自 `ops_rules` 注册表，且 `scan()` 只放行 SELECT；
   写入只经过本文件登记的几条模板语句，可写的列一目了然。
2) 账号分工：`ops_reader` 只读，且只授权到清单内的业务表；`ops_writer` 只写 ops_* 表，对业务表零写权限。

连接参数中 host/port/库名走配置（`mall.ops.db.*`，缺省 127.0.0.1:3307/mall）；
口令只从环境变量读取（`MALL_OPS_READER_PASSWORD` / `MALL_OPS_WRITER_PASSWORD`），缺失时直接报错，不静默退化。

连接固定走 TLS：MySQL 8 的 `caching_sha2_password` 在非 TLS 下做全量认证需要 `cryptography` 包，
而这一层只允许依赖 PyMySQL，因此改用安全信道内的 `conn._secure` 分支（pymysql/_auth.py:257-260）
替代 RSA 加密那一步。本地是自签证书，所以不校验证书链 —— 这不是生产环境该有的配置。
"""

from __future__ import annotations

import datetime as dt
import json
import os
import secrets
import ssl
from dataclasses import dataclass
from urllib.parse import unquote, urlparse

import pymysql
import pymysql.cursors

from app import ops_rules


class DbError(RuntimeError):
    """连接参数缺失或口令缺位；由调用方处理，本层不吞掉。"""


@dataclass(frozen=True)
class DbConfig:
    host: str = "127.0.0.1"
    port: int = 3307
    database: str = "mall"
    reader_user: str = "ops_reader"
    reader_password: str = ""
    writer_user: str = "ops_writer"
    writer_password: str = ""

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None, *,
                 host: str | None = None, port: int | None = None,
                 database: str | None = None) -> "DbConfig":
        """环境变量优先于传入的配置缺省值；口令缺位时直接报错，不提供默认口令。"""
        env = os.environ if env is None else env
        reader_pwd = (env.get("MALL_OPS_READER_PASSWORD") or "").strip()
        writer_pwd = (env.get("MALL_OPS_WRITER_PASSWORD") or "").strip()
        if not reader_pwd:
            raise DbError("缺环境变量 MALL_OPS_READER_PASSWORD（口令只走环境变量，⛔ 不进文件/日志）")
        if not writer_pwd:
            raise DbError("缺环境变量 MALL_OPS_WRITER_PASSWORD（口令只走环境变量，⛔ 不进文件/日志）")
        return cls(
            host=(env.get("MALL_OPS_DB_HOST") or host or "127.0.0.1").strip(),
            port=int(env.get("MALL_OPS_DB_PORT") or port or 3307),
            database=(env.get("MALL_OPS_DB_NAME") or database or "mall").strip(),
            reader_user=(env.get("MALL_OPS_READER_USER") or "ops_reader").strip(),
            reader_password=reader_pwd,
            writer_user=(env.get("MALL_OPS_WRITER_USER") or "ops_writer").strip(),
            writer_password=writer_pwd,
        )

    @classmethod
    def from_mysql_url(cls, url: str) -> "DbConfig":
        """从 `mysql://user:pw@host:port/db` 解析连接参数，同一个账号兼读写（供测试和本地脚本使用）。"""
        parsed = urlparse(url)
        if parsed.scheme != "mysql" or not parsed.hostname or not parsed.path.strip("/"):
            raise DbError(f"MALL_OPS_TEST_MYSQL 形状应为 mysql://user:pw@host:port/db，实际：{url[:16]}…")
        user = unquote(parsed.username or "")
        password = unquote(parsed.password or "")
        return cls(
            host=parsed.hostname, port=parsed.port or 3306,
            database=parsed.path.strip("/"),
            reader_user=user, reader_password=password,
            writer_user=user, writer_password=password,
        )


def _tls_context() -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def _connect(cfg: DbConfig, user: str, password: str, *,
             connect_timeout: int = 5, read_timeout: int = 15) -> pymysql.connections.Connection:
    # 超时默认值沿用业务读写档（连接 5 秒 / 读 15 秒）；就绪检查传 1 秒，由调用方收紧，不改这里。
    return pymysql.connect(
        host=cfg.host, port=cfg.port, user=user, password=password, database=cfg.database,
        charset="utf8mb4", autocommit=True, cursorclass=pymysql.cursors.DictCursor,
        read_timeout=read_timeout, connect_timeout=connect_timeout, ssl=_tls_context())


def open_reader(cfg: DbConfig, *, connect_timeout: int = 5,
                read_timeout: int = 15) -> pymysql.connections.Connection:
    """只读连接（`ops_reader` 账号）；超时可按调用方收紧（就绪检查用 1 秒）。"""
    return _connect(cfg, cfg.reader_user, cfg.reader_password,
                    connect_timeout=connect_timeout, read_timeout=read_timeout)


def open_writer(cfg: DbConfig) -> pymysql.connections.Connection:
    """写入连接（`ops_writer` 账号，只碰 ops_* 表）。"""
    return _connect(cfg, cfg.writer_user, cfg.writer_password)


# ---------------------------------------------------------------------------
# 写入模板：条数可数，列清单本身就是这个账号的授权范围，多写一列就会被数据库拒绝（错误码 1143）
# ---------------------------------------------------------------------------

#: 列清单逐字对应 `upgrade-ops-user.sql` 里 `ops_writer` 对 `ops_incident` 的列级 INSERT 授权（9 列）。
#: 授权外的三列 `status`/`last_seen_at`/`detect_count` 不在语句里：`status` 取表结构默认值 1（OPEN），
#: 另两列建行时为空或使用默认值，首次归并时由列级 UPDATE 授权补上。
#: 语句里多带一列的后果是整条 INSERT 被拒（1143），本地用真实账号复现过一次。
SQL_INCIDENT_INSERT = (
    "INSERT INTO ops_incident (incident_no, fingerprint, type, severity, order_id, order_sn,"
    " title, detected_at, source)"
    " VALUES (%s, %s, %s, %s, %s, %s, %s, NOW(), 1)")

#: 归并只更新 `last_seen_at`/`detect_count` 两列，正好落在列级 UPDATE 授权范围内；
#: 活动状态的取值集合由 `ACTIVE_STATUSES` 生成
SQL_INCIDENT_MERGE_TPL = (
    "UPDATE ops_incident SET last_seen_at = NOW(), detect_count = detect_count + 1"
    " WHERE fingerprint = %s AND status IN ({statuses})")

SQL_EVIDENCE_INSERT = (
    "INSERT INTO ops_incident_evidence (incident_id, source_type, reference_id, payload,"
    " observed_at, collected_by) VALUES (%s, %s, %s, %s, %s, %s)")

#: 历史直插模板：仅旧路径/测试承底；生产人工与 Agent 草稿必须走受控过程。
#: `ops_writer` 自 L0a-2 起对 `ops_repair_plan` 只有 SELECT，列级 INSERT 已撤。
SQL_REPAIR_PLAN_INSERT = (
    "INSERT INTO ops_repair_plan (incident_id, version, action, preconditions, params,"
    " risk_level, risk_hint, reason, created_by)"
    " VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)")

#: 下一版号从库里查（`ops_writer` 对 `ops_repair_plan` 有 SELECT 权限），不靠应用侧自己记数。
SQL_REPAIR_PLAN_MAX_VERSION = (
    "SELECT COALESCE(MAX(version), 0) AS v FROM ops_repair_plan WHERE incident_id = %s")

#: 事件号用的 Crockford Base32 字母表（去掉 I/L/O/U 这几个易混字符）
_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def new_incident_no(now: dt.datetime | None = None) -> str:
    """生成 `INC-{yyyyMMdd}-{8 位 Crockford Base32}` 形式的事件号；撞唯一键时由 upsert_incident 重试。"""
    day = (now or dt.datetime.now()).strftime("%Y%m%d")
    code = "".join(secrets.choice(_CROCKFORD) for _ in range(8))
    return f"INC-{day}-{code}"


def scan(conn: pymysql.connections.Connection, sql: str, params: dict) -> list[dict]:
    """执行一条注册表里的只读扫描；非 SELECT 在这里直接拒绝，保证读路径只有白名单一种形状。"""
    if not sql.lstrip().upper().startswith("SELECT"):
        raise ValueError("scan() 只放行 SELECT —— 检测器的读路径白名单（卡 M3）")
    with conn.cursor() as cur:
        cur.execute(sql, params)
        return list(cur.fetchall())


def upsert_incident(conn: pymysql.connections.Connection, *, fingerprint: str,
                    incident_type: str, severity: int, title: str,
                    order_id: int | None = None, order_sn: str | None = None,
                    dedup_statuses: tuple[int, ...] | None = None) -> tuple[int | None, bool]:
    """新建或归并事件，返回 `(incident_id, created)`。

    并发下的重复全部交给数据库兜底：同指纹撞上唯一键 `uk_ops_incident_fp_active`（错误码 1062）就转为归并
    （更新 `last_seen_at`/`detect_count`）；归并影响 0 行说明那个活动槽刚被让出（事件已转终态），重试插入。
    事件号撞 `uk_ops_incident_no` 时重新生成，连续失败若干次后报错保留审计线索。

    归并分支返回的 id 是 None：`ops_writer` 对 `ops_incident` 没有 SELECT 权限（只有列级 INSERT/UPDATE），
    所以归并不回查 id；证据只在事件新建时写入。新建分支的 id 来自 `lastrowid`，不需要 SELECT。
    """
    statuses = tuple(dedup_statuses if dedup_statuses is not None else ops_rules.ACTIVE_STATUSES)
    status_list = ", ".join(str(int(s)) for s in statuses)
    merge_sql = SQL_INCIDENT_MERGE_TPL.format(statuses=status_list)

    for _ in range(6):
        try:
            with conn.cursor() as cur:
                cur.execute(SQL_INCIDENT_INSERT, (new_incident_no(), fingerprint, incident_type,
                                                  severity, order_id, order_sn, title))
                return int(cur.lastrowid), True
        except pymysql.err.IntegrityError as exc:
            code = exc.args[0] if exc.args else None
            message = str(exc.args[1]) if len(exc.args) > 1 else ""
            if code == 1062 and "uk_ops_incident_fp_active" in message:
                with conn.cursor() as cur:
                    cur.execute(merge_sql, (fingerprint,))
                    if cur.rowcount == 1:
                        return None, False
                # 影响 0 行 = 活动槽恰在此时被让出（事件转了终态），重试插入
                continue
            if code == 1062 and "uk_ops_incident_no" in message:
                continue
            raise
    raise DbError(f"事件号重生成超限/归并互斥未收敛：fingerprint={fingerprint}")


def upsert_incident_with_evidence(conn: pymysql.connections.Connection, *, fingerprint: str,
                                  incident_type: str, severity: int, title: str,
                                  order_id: int | None = None, order_sn: str | None = None,
                                  evidences=(), incident_no: str | None = None,
                                  manage_transaction: bool = True
                                  ) -> tuple[int, bool, int]:
    """事件 upsert + 证据幂等补齐（同一过程事务）；返回 `(incident_id, created, evidence_inserted)`。

    归并分支也写证据：证据按 `(incident_id, source_type, reference_id)` 去重，重放不重复。
    `manage_transaction=False` 时由调用方（分页扫描）统一 begin/commit，游标与命中同事务。
    """
    no = incident_no or new_incident_no()
    payload = json.dumps([
        {"source_type": int(source_type), "reference_id": str(reference_id),
         "payload": dict(item_payload or {})}
        for source_type, reference_id, item_payload in evidences
    ], ensure_ascii=False, default=str)
    if manage_transaction:
        conn.begin()
    try:
        with conn.cursor() as cur:
            cur.execute("CALL ops_detect_upsert_incident(%s,%s,%s,%s,%s,%s,%s,%s)", (
                no, fingerprint, incident_type, int(severity), order_id, order_sn, title, payload))
            row = cur.fetchone()
            while cur.nextset():
                pass
        if manage_transaction:
            conn.commit()
    except Exception:
        if manage_transaction:
            conn.rollback()
        raise
    if not row or row.get("result_code") != "UPSERTED" or not int(row.get("incident_id") or 0):
        raise DbError(f"事件 upsert 失败：{(row or {}).get('result_code', 'no-row')}")
    return int(row["incident_id"]), bool(row["created"]), int(row["evidence_inserted"])


class DetectCursorStore:
    """检测器 keyset 游标读写（同一 writer 连接；`save` 不提交，由调用方与命中写同事务）。"""

    def __init__(self, conn: pymysql.connections.Connection, rule_version: str) -> None:
        self._conn = conn
        self.rule_version = rule_version

    def load(self, rule_id: str) -> dict:
        with self._conn.cursor() as cur:
            cur.execute("SELECT cursor_key, upper_bound, scan_id, rule_version"
                        " FROM ops_detect_cursor WHERE rule_id = %s", (rule_id,))
            row = cur.fetchone()
        if not row:
            return {"cursor_key": 0, "upper_bound": 0, "scan_id": None,
                    "rule_version": self.rule_version}
        return {"cursor_key": int(row["cursor_key"]), "upper_bound": int(row["upper_bound"]),
                "scan_id": row.get("scan_id"), "rule_version": row.get("rule_version")}

    def save(self, rule_id: str, *, cursor_key: int, upper_bound: int,
             scan_id: str | None) -> None:
        with self._conn.cursor() as cur:
            cur.execute(
                "INSERT INTO ops_detect_cursor"
                " (rule_id, cursor_key, upper_bound, scan_id, rule_version)"
                " VALUES (%s, %s, %s, %s, %s)"
                " ON DUPLICATE KEY UPDATE cursor_key = VALUES(cursor_key),"
                " upper_bound = VALUES(upper_bound), scan_id = VALUES(scan_id),"
                " rule_version = VALUES(rule_version)",
                (rule_id, int(cursor_key), int(upper_bound), scan_id, self.rule_version))


# ---------------------------------------------------------------------------
# 证据补偿队列（L1a）：历史缺证据 / 跨源证据的可恢复补齐
#   入队幂等（evidence_key 唯一），认领→补证→推进状态同事务；通道不可用留 PENDING
#   下轮重试，达尝试上限转 FAILED（⛔ 无限重试）。pending/failed 供查询与告警。
# ---------------------------------------------------------------------------

#: 单条补偿任务的最大尝试次数（达到即 FAILED；⛔ 无限重试把通道故障放大成永久积压）
EVIDENCE_BACKLOG_MAX_ATTEMPTS = 5

SQL_BACKLOG_ENQUEUE = (
    "INSERT INTO ops_evidence_backlog"
    " (evidence_key, incident_id, kind, source_type, reference_id, payload)"
    " VALUES (%s, %s, %s, %s, %s, %s)"
    " ON DUPLICATE KEY UPDATE id = id")   # 撞幂等键 = no-op（affected_rows 0）


def enqueue_evidence_backlog(conn: pymysql.connections.Connection, *, evidence_key: str,
                             incident_id: int, kind: str, source_type: int,
                             reference_id: str, payload: dict,
                             manage_transaction: bool = True) -> bool:
    """幂等入队一条补偿任务；返回是否新入队（撞 evidence_key 的重复入队是 no-op → False）。"""
    if manage_transaction:
        conn.begin()
    try:
        with conn.cursor() as cur:
            affected = cur.execute(SQL_BACKLOG_ENQUEUE, (
                evidence_key, int(incident_id), str(kind), int(source_type),
                str(reference_id), json.dumps(payload, ensure_ascii=False, default=str)))
        if manage_transaction:
            conn.commit()
    except Exception:
        if manage_transaction:
            conn.rollback()
        raise
    return int(affected or 0) > 0


def _json_object(value) -> dict:
    """JSON 列读回可能是 dict（替身）或 str/bytes（真 pymysql）；统一成 dict，残缺值回空 dict。"""
    if isinstance(value, dict):
        return value
    if isinstance(value, (bytes, bytearray)):
        value = value.decode("utf-8", errors="replace")
    if isinstance(value, str) and value.strip():
        try:
            data = json.loads(value)
            return data if isinstance(data, dict) else {}
        except Exception:  # noqa: BLE001 —— 残缺 payload 由调用方按缺字段处理
            return {}
    return {}


def load_evidence_backlog(conn: pymysql.connections.Connection, *, limit: int = 20) -> list[dict]:
    """取一批待补齐任务（PENDING 且未达尝试上限，按 id 先进先出）。

    `payload` 在真库经 pymysql 读回是 JSON 字符串、在替身里是 dict；这里统一解码成 dict，
    ⛔ 让调用方踩 `'str' object has no attribute 'get'`（2026-10-26 主库真跑现证）。
    """
    rows = scan(conn, "SELECT id, evidence_key, incident_id, kind, source_type, reference_id,"
                      " payload, attempts FROM ops_evidence_backlog"
                      " WHERE status = 'PENDING' AND attempts < %s ORDER BY id LIMIT %s",
                (EVIDENCE_BACKLOG_MAX_ATTEMPTS, max(1, int(limit))))
    for row in rows:
        row["payload"] = _json_object(row.get("payload"))
    return rows


def mark_evidence_backlog(conn: pymysql.connections.Connection, *, entry_id: int, ok: bool,
                          error: str | None = None, manage_transaction: bool = True) -> str:
    """推进补偿任务状态：成功 → DONE；失败 → attempts+1（达上限转 FAILED，否则留 PENDING）。"""
    if manage_transaction:
        conn.begin()
    try:
        with conn.cursor() as cur:
            if ok:
                cur.execute("UPDATE ops_evidence_backlog SET status = 'DONE', last_error = NULL"
                            " WHERE id = %s", (int(entry_id),))
                new_status = "DONE"
            else:
                cur.execute(
                    "UPDATE ops_evidence_backlog"
                    " SET attempts = attempts + 1, last_error = %s,"
                    " status = IF(attempts + 1 >= %s, 'FAILED', 'PENDING')"
                    " WHERE id = %s",
                    ((error or "")[:512], EVIDENCE_BACKLOG_MAX_ATTEMPTS, int(entry_id)))
                cur.execute("SELECT status FROM ops_evidence_backlog WHERE id = %s",
                            (int(entry_id),))
                row = cur.fetchone()
                new_status = str((row or {}).get("status") or "PENDING")
        if manage_transaction:
            conn.commit()
    except Exception:
        if manage_transaction:
            conn.rollback()
        raise
    return new_status


def evidence_backlog_status(conn: pymysql.connections.Connection) -> dict:
    """队列存量读数（pending/failed 可查询）：各状态条数 + 最早 pending 入队时刻（告警用）。"""
    rows = scan(conn, "SELECT status, COUNT(*) AS n, MIN(created_at) AS oldest"
                      " FROM ops_evidence_backlog GROUP BY status", {})
    out = {"pending": 0, "failed": 0, "done": 0, "oldest_pending": None}
    for row in rows:
        key = str(row.get("status") or "").lower()
        if key in out:
            out[key] = int(row.get("n") or 0)
        if key == "pending":
            out["oldest_pending"] = row.get("oldest")
    return out


def find_incidents_without_evidence(conn: pymysql.connections.Connection, *,
                                    limit: int = 200) -> list[dict]:
    """缺证据的事件（含历史遗留行）：补偿队列的入队来源（reader，只读）。"""
    return scan(conn, "SELECT i.id, i.type, i.order_id, i.order_sn FROM ops_incident i"
                      " WHERE NOT EXISTS (SELECT 1 FROM ops_incident_evidence e"
                      " WHERE e.incident_id = i.id) ORDER BY i.id LIMIT %s",
                (max(1, int(limit)),))


def append_evidence(conn: pymysql.connections.Connection, *, incident_id: int,
                    source_type: int, reference_id: str, payload: dict,
                    observed_at: dt.datetime | None = None,
                    collected_by: str = "detector") -> int:
    """追加一条证据（source_type：1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT）。"""
    with conn.cursor() as cur:
        cur.execute(SQL_EVIDENCE_INSERT, (
            incident_id, source_type, reference_id,
            json.dumps(payload, ensure_ascii=False, default=str),
            observed_at or dt.datetime.now(), collected_by))
        return int(cur.lastrowid)


def next_plan_version(conn: pymysql.connections.Connection, incident_id: int) -> int:
    """同一事件下的下一版号 = 当前最大版号 + 1，每次建行时现算，不维护应用侧计数器。"""
    with conn.cursor() as cur:
        cur.execute(SQL_REPAIR_PLAN_MAX_VERSION, (incident_id,))
        row = cur.fetchone()
    return int((row or {}).get("v") or 0) + 1


def manual_draft_repair_plan(conn: pymysql.connections.Connection, *, incident_id: int, action: str,
                             preconditions: dict, params: dict, risk_level: int,
                             risk_hint: str | None = None, reason: str = "",
                             created_by: str = "manual") -> int | None:
    """人工建计划唯一写入入口：CALL definer 过程，⛔ 应用账号不直插 ops_repair_plan。"""
    with conn.cursor() as cur:
        cur.execute(
            "CALL ops_manual_draft_plan(%s,%s,%s,%s,%s,%s,%s,%s)",
            (incident_id, action,
             json.dumps(dict(preconditions), ensure_ascii=False, default=str),
             json.dumps(params or {}, ensure_ascii=False, default=str),
             int(risk_level), risk_hint, reason, created_by))
        row = cur.fetchone()
        while cur.nextset():
            pass
    if not row:
        raise DbError(f"人工建计划过程未回结果：incident_id={incident_id}")
    code = str(row.get("result_code") or "")
    if code == "ACTIVE_PLAN_EXISTS":
        return None
    if code != "DRAFTED" or not row.get("plan_id"):
        raise DbError(f"人工建计划过程失败：incident_id={incident_id} code={code or 'NO_CODE'}")
    return int(row["plan_id"])


def draft_repair_plan(conn: pymysql.connections.Connection, *, incident_id: int, action: str,
                      preconditions: dict, params: dict, risk_level: int,
                      risk_hint: str | None = None, reason: str = "",
                      created_by: str = "agent", max_attempts: int = 6) -> int | None:
    """起草一行状态为 `PLAN_READY(1)` 的计划，返回新的 `plan_id`；该事件已有活动计划时返回 None。

    - `status` 由表结构默认值落成 `PLAN_READY(1)`、资格位落 0、审批三列留 NULL：这是"Agent 只能产出
      待审批计划"在数据库侧的兜底（可写列就是上面的授权清单，多一列就会被拒绝，错误码 1143）。
    - 撞 `uk_ops_plan_active`（1062）说明该事件已有一条非终态计划，此时放弃起草：一个事件同时只允许
      一个活动计划，既不抢占，也不修改旧行；旧版本需要先用 `ops_plan_transition` 转成终态让出活动槽。
    - 撞 `uk_ops_plan_version`（1062）说明并发起草抢了同一个版号，重新取 MAX 后重试。
    """
    for _ in range(max_attempts):
        version = next_plan_version(conn, incident_id)
        try:
            with conn.cursor() as cur:
                cur.execute(SQL_REPAIR_PLAN_INSERT, (
                    incident_id, version, action,
                    json.dumps(dict(preconditions), ensure_ascii=False, default=str),
                    json.dumps(params or {}, ensure_ascii=False, default=str),
                    int(risk_level), risk_hint, reason, created_by))
                return int(cur.lastrowid)
        except pymysql.err.IntegrityError as exc:
            code = exc.args[0] if exc.args else None
            message = str(exc.args[1]) if len(exc.args) > 1 else ""
            if code == 1062 and "uk_ops_plan_active" in message:
                return None
            if code == 1062 and "uk_ops_plan_version" in message:
                continue
            raise
    raise DbError(f"计划版号重生成超限：incident_id={incident_id}")


class ObservationStore:
    """L1f 观察快照写入（仅 INSERT；重复 observation_id 按幂等忽略）。

    为什么不用 `ON DUPLICATE KEY UPDATE`：`ops_writer` 对这张表**只有 SELECT/INSERT**
    （见 upgrade-ops-l1bd-facts.sql 的授权段）——观察是"当时读到什么"的历史，⛔ 允许改写。
    重复只可能是同一毫秒的同一来源重跑，直接用 IntegrityError 分支吞掉。
    """

    INSERT_SQL = (
        "INSERT INTO ops_observation_snapshot"
        " (observation_id, source, object_type, object_id, order_id, observed_at,"
        "  freshness_seconds, completeness, error_code, error_message, metrics, collector_version)"
        " VALUES (%(observation_id)s, %(source)s, %(object_type)s, %(object_id)s, %(order_id)s,"
        "  %(observed_at)s, %(freshness_seconds)s, %(completeness)s, %(error_code)s,"
        "  %(error_message)s, %(metrics)s, %(collector_version)s)"
    )

    def __init__(self, conn: pymysql.connections.Connection) -> None:
        self._conn = conn

    def save(self, row: dict) -> bool:
        """写一条；返回 True=新写入、False=重复键（视为幂等成功）。其他异常原样抛出。"""
        try:
            with self._conn.cursor() as cur:
                cur.execute(self.INSERT_SQL, row)
            self._conn.commit()
            return True
        except pymysql.err.IntegrityError as exc:
            self._conn.rollback()
            if exc.args and exc.args[0] == 1062:
                return False
            raise


class JobHealthStore:
    """L4c 任务运行账读写（作业侧写心跳；巡检侧只读）。

    - `last_success_at` 只在调用方明确传 `success=True` 的那次更新；空转心跳⛔ 冒充成功。
    - 失败计数在 SQL 里自增（`consecutive_failures + 1`），避免先读后写丢并发。
    - 每次写入立即提交：心跳是独立观测数据，不参与业务事务。
    """

    def __init__(self, conn: pymysql.connections.Connection) -> None:
        self._conn = conn

    def _commit(self, sql: str, params: tuple) -> None:
        with self._conn.cursor() as cur:
            cur.execute(sql, params)
        self._conn.commit()

    def mark_started(self, job_id: str, instance_id: str, *, deadline_at: dt.datetime | None = None,
                     backlog: int | None = None) -> None:
        self._commit(
            "INSERT INTO ops_job_heartbeat"
            " (job_id, instance_id, enabled, last_started_at, last_heartbeat_at, deadline_at,"
            "  consecutive_failures, backlog)"
            " VALUES (%s, %s, 1, NOW(3), NOW(3), %s, 0, %s)"
            " ON DUPLICATE KEY UPDATE instance_id = VALUES(instance_id), enabled = 1,"
            "  last_started_at = VALUES(last_started_at), last_heartbeat_at = NOW(3),"
            "  deadline_at = VALUES(deadline_at), backlog = VALUES(backlog)",
            (job_id, instance_id, deadline_at, backlog))

    def mark_heartbeat(self, job_id: str, instance_id: str, *,
                       deadline_at: dt.datetime | None = None, backlog: int | None = None) -> None:
        self._commit(
            "INSERT INTO ops_job_heartbeat"
            " (job_id, instance_id, enabled, last_heartbeat_at, deadline_at, consecutive_failures, backlog)"
            " VALUES (%s, %s, 1, NOW(3), %s, 0, %s)"
            " ON DUPLICATE KEY UPDATE instance_id = VALUES(instance_id), enabled = 1,"
            "  last_heartbeat_at = NOW(3), deadline_at = VALUES(deadline_at), backlog = VALUES(backlog)",
            (job_id, instance_id, deadline_at, backlog))

    def mark_success(self, job_id: str, instance_id: str, *,
                     backlog: int | None = None, deadline_at: dt.datetime | None = None) -> None:
        self._commit(
            "INSERT INTO ops_job_heartbeat"
            " (job_id, instance_id, enabled, last_heartbeat_at, last_success_at, deadline_at,"
            "  consecutive_failures, backlog)"
            " VALUES (%s, %s, 1, NOW(3), NOW(3), %s, 0, %s)"
            " ON DUPLICATE KEY UPDATE instance_id = VALUES(instance_id), enabled = 1,"
            "  last_heartbeat_at = NOW(3), last_success_at = NOW(3), consecutive_failures = 0,"
            "  backlog = VALUES(backlog), deadline_at = VALUES(deadline_at),"
            "  last_error_code = NULL, last_error_at = NULL",
            (job_id, instance_id, deadline_at, backlog))

    def mark_failure(self, job_id: str, instance_id: str, error_code: str, *,
                     backlog: int | None = None, deadline_at: dt.datetime | None = None) -> None:
        self._commit(
            "INSERT INTO ops_job_heartbeat"
            " (job_id, instance_id, enabled, last_heartbeat_at, deadline_at, consecutive_failures,"
            "  backlog, last_error_code, last_error_at)"
            " VALUES (%s, %s, 1, NOW(3), %s, 1, %s, %s, NOW(3))"
            " ON DUPLICATE KEY UPDATE instance_id = VALUES(instance_id), enabled = 1,"
            "  last_heartbeat_at = NOW(3), deadline_at = VALUES(deadline_at),"
            "  consecutive_failures = consecutive_failures + 1, backlog = VALUES(backlog),"
            "  last_error_code = VALUES(last_error_code), last_error_at = NOW(3)",
            (job_id, instance_id, deadline_at, backlog, error_code))

    def disable(self, job_id: str) -> None:
        """显式停用：巡检不再告警，但保留最后心跳供审计。"""
        self._commit("UPDATE ops_job_heartbeat SET enabled = 0 WHERE job_id = %s", (job_id,))

    def close(self) -> None:
        try:
            self._conn.close()
        except Exception:
            pass
