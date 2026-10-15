# -*- coding: utf-8 -*-
"""MallOps 检测器的数据库访问层（卡 M3 · db_ops）。

两条结构性纪律（写死在代码形状里）：
1) ⛔ 不拼任意 SQL —— 扫描 SQL 全部来自 `ops_rules` 注册表，且 `scan()` 只放行 SELECT；
   写入只经本文件登记的白名单模板（INSERT/UPDATE 数得清）。
2) 账号分工照 03 §5：`ops_reader` 只读（业务表白名单 G-01..G-11）；`ops_writer` 只写 ops_* 表（业务表零写）。

连接参数：host/port/name 走配置（`mall.ops.db.*`，缺省 127.0.0.1:3307/mall）；
**口令只走环境变量**（`MALL_OPS_READER_PASSWORD` / `MALL_OPS_WRITER_PASSWORD`），缺了直接 fail-loud。

🔴 走 TLS 连接是有意的：MySQL8 的 `caching_sha2_password` 非 TLS 全量认证需要 `cryptography` 包，
而卡 M3 禁做清单写着「mall-ai 新增 PyMySQL 以外依赖」⇒ 用安全信道内的 `conn._secure` 分支
（pymysql/_auth.py:257-260）换掉 RSA 加密那一段；本地自签证书故不验证链（⛔ 别把它当生产配置）。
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
    """连接参数缺失/凭据缺位。只在调用期抛出，运行期不 catch。"""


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
        """环境变量优先于传入的配置缺省值；口令缺位 fail-loud（⛔ 不给默认口令）。"""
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
        """`mysql://user:pw@host:port/db`（判据/探针用；同一枚账号兼读写）。"""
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
    """只读连接（ops_reader）。"""
    return _connect(cfg, cfg.reader_user, cfg.reader_password)


def open_writer(cfg: DbConfig) -> pymysql.connections.Connection:
    """写入连接（ops_writer，只碰 ops_* 表）。"""
    return _connect(cfg, cfg.writer_user, cfg.writer_password)


# ---------------------------------------------------------------------------
# 白名单模板（数得清的两条写入语句；列清单 = M1 授权面本身，⛔ 多一列就 1143）
# ---------------------------------------------------------------------------

#: 🔴 列清单逐字 = `upgrade-ops-user.sql` G-20 的列级 INSERT 授权（9 列）。三个**授权外列**：
#: `status`/`last_seen_at`/`detect_count` —— status 取 DDL 默认 1（OPEN），另两列建行时为空/默认，
#: 首次归并时由 G-21 的列级 UPDATE 补。本批现场演示在真账号上现抓过一版多带 `status` 的 1143。
SQL_INCIDENT_INSERT = (
    "INSERT INTO ops_incident (incident_no, fingerprint, type, severity, order_id, order_sn,"
    " title, detected_at, source)"
    " VALUES (%s, %s, %s, %s, %s, %s, %s, NOW(), 1)")

#: 归并只碰 `last_seen_at`/`detect_count` 两列（= G-21 的列级 UPDATE 授权面）；
#: 活动集 `status IN (…)` 由 `ACTIVE_STATUSES` 生成
SQL_INCIDENT_MERGE_TPL = (
    "UPDATE ops_incident SET last_seen_at = NOW(), detect_count = detect_count + 1"
    " WHERE fingerprint = %s AND status IN ({statuses})")

SQL_EVIDENCE_INSERT = (
    "INSERT INTO ops_incident_evidence (incident_id, source_type, reference_id, payload,"
    " observed_at, collected_by) VALUES (%s, %s, %s, %s, %s, %s)")

#: 事件号 Crockford Base32（无 I/L/O/U 易混字符；决策 1.1）
_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def new_incident_no(now: dt.datetime | None = None) -> str:
    """`INC-{yyyyMMdd}-{8 位 Crockford Base32}`（唯一键兜底 + 撞号重生成见 upsert_incident）。"""
    day = (now or dt.datetime.now()).strftime("%Y%m%d")
    code = "".join(secrets.choice(_CROCKFORD) for _ in range(8))
    return f"INC-{day}-{code}"


def scan(conn: pymysql.connections.Connection, sql: str, params: dict) -> list[dict]:
    """执行一条注册表里的只读扫描。⛔ 非 SELECT 在守卫上当场死（白名单纪律）。"""
    if not sql.lstrip().upper().startswith("SELECT"):
        raise ValueError("scan() 只放行 SELECT —— 检测器的读路径白名单（卡 M3）")
    with conn.cursor() as cur:
        cur.execute(sql, params)
        return list(cur.fetchall())


def upsert_incident(conn: pymysql.connections.Connection, *, fingerprint: str,
                    incident_type: str, severity: int, title: str,
                    order_id: int | None = None, order_sn: str | None = None,
                    dedup_statuses: tuple[int, ...] | None = None) -> tuple[int | None, bool]:
    """建/归并事件：返回 `(incident_id, created)`。

    并发与并发的兜底全在数据库：同指纹撞 `uk_ops_incident_fp_active`（1062）⇒ 归并
    （`last_seen_at`/`detect_count`）；活动坑刚被让出（归并 0 行）⇒ 重试插入。
    事件号撞 `uk_ops_incident_no` ⇒ 重生成（决策 1.1：≤5 次后报错留审计）。

    🔴 **合并分支的 id 是 None**：`ops_writer` 对 `ops_incident` **没有 SELECT 授权**
    （G-20/G-21 只有列级 INSERT/UPDATE）⇒ 归并不回查 id；证据只在**新建**时落
    （02 §1.5「首批证据」语义）。建行分支的 id 来自 `lastrowid`，不需要 SELECT。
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
                # 0 行 = 活动坑恰在此时被让出（转终态）⇒ 重试插入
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
