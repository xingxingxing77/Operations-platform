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


def _connect(cfg: DbConfig, user: str, password: str) -> pymysql.connections.Connection:
    return pymysql.connect(
        host=cfg.host, port=cfg.port, user=user, password=password, database=cfg.database,
        charset="utf8mb4", autocommit=True, cursorclass=pymysql.cursors.DictCursor,
        read_timeout=15, connect_timeout=5, ssl=_tls_context())


def open_reader(cfg: DbConfig) -> pymysql.connections.Connection:
    """只读连接（`ops_reader` 账号）。"""
    return _connect(cfg, cfg.reader_user, cfg.reader_password)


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

#: 列清单逐字对应 `upgrade-ops-user.sql` 里 `ops_writer` 对 `ops_repair_plan` 的列级 INSERT 授权（9 列）。
#: 授权外的四列：`status`（取表结构默认值 1 = PLAN_READY）、`approval_eligible`（默认 0）以及审批三列
#: `approved_by`/`approved_at`/`approved_command_digest`。
#: `status` 必须在清单之外：列级 INSERT 权限只决定能否给这一列赋值、不限制值域，
#: 语句里带上它就能插出"一出生就是 APPROVED"的计划，等于绕过整条审批链。
#: `ops_writer_admin` 账号连这条 INSERT 的权限都没有，所以起草计划只能由 mall-ai 经本函数完成。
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
