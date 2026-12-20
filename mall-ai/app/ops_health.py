# -*- coding: utf-8 -*-
"""L4c 独立健康检查：任务心跳判定 + 系统类事件。

为什么要独立进程：worker/检测器/观察器不能自己证明自己还活着。
本模块只做两件事：
1. **判定**（纯函数 `evaluate`）：按 heartbeat/deadline 契约把每个作业分成
   `healthy / stale / missing / disabled / unavailable`；⛔ "没启动"自动当停用。
2. **记账**（`raise_incidents`）：stale/missing 用稳定指纹建系统类 incident，
   重复巡检只累加 detect_count、不刷事件。恢复后由人关单；`append_recovery_evidence`
   给仍在活动状态的同一 incident 补一条恢复证据（不改业务状态、不自动关单）。
3. **补偿队列**：同一轮读 `ops_evidence_backlog` 的 failed 存量与队列可读性；
   failed>0 或队列读不到 ⇒ 以 `system:health:ops_evidence_backlog` 稳定指纹建系统事件，
   pending 只作为读数（正常积压不等于故障）。

系统类事件的指纹统一前缀 `system:health:`；`jobs/ops_worker.py` 按这个前缀
把它们排除在自动诊断候选之外（避免"诊断坏了→自己诊断自己"的付费循环）。
"""

from __future__ import annotations

import datetime as dt
import logging
import re
from dataclasses import dataclass
from typing import Iterable, Mapping

from app import ops_rules

LOGGER = logging.getLogger("mall-ai.ops_health")

SYSTEM_INCIDENT_PREFIX = "system:health:"
SYSTEM_INCIDENT_TYPE = "SYSTEM_JOB_STALE"

HEALTHY = "healthy"
STALE = "stale"
MISSING = "missing"
DISABLED = "disabled"
UNAVAILABLE = "unavailable"


@dataclass(frozen=True)
class JobPolicy:
    stale_after_seconds: int
    expected_interval_seconds: int
    required: bool = True
    #: 可选的"连续失败"阈值：None（缺省）= 不看失败次数，行为与旧版逐字相同。
    #: 只有明确需要的作业才设值（A-P6 的 /ready 探测器设 3 次）。
    alert_after_consecutive_failures: int | None = None


#: 作业 → 失联阈值。阈值按"预期间隔的 3 倍"推导，⛔ 固定"失败五次"代替存活判断。
#:   ops_health 自己不由自己巡检（由外部部署监控），这里只登记它不参与缺失判定。
JOB_POLICIES: dict[str, JobPolicy] = {
    "ops_worker": JobPolicy(stale_after_seconds=180, expected_interval_seconds=30),
    "ops_detect": JobPolicy(stale_after_seconds=180, expected_interval_seconds=60),
    "ops_observe": JobPolicy(stale_after_seconds=300, expected_interval_seconds=60),
    "ops_metrics_snapshot": JobPolicy(stale_after_seconds=120, expected_interval_seconds=60),
    "ops_health": JobPolicy(stale_after_seconds=120, expected_interval_seconds=15, required=False),
    # P3-2 告警分发器：常驻间隔默认 15s；required=False——没部署不告警（它自己就是告警链路的一环）。
    "ops_alert_dispatcher": JobPolicy(stale_after_seconds=120, expected_interval_seconds=15, required=False),
    # A-P6：/ready 独立探测器每 10 秒一次；连续 3 次失败判异常（心跳仍新鲜也要报）。
    # required=False：没部署这个探测器时，不能靠"缺失"制造假告警。
    "ops_ready_probe": JobPolicy(stale_after_seconds=120, expected_interval_seconds=10,
                                 required=False, alert_after_consecutive_failures=3),
}


@dataclass(frozen=True)
class JobHealth:
    job_id: str
    status: str
    reason: str
    instance_id: str | None = None
    last_started_at: dt.datetime | None = None
    last_heartbeat_at: dt.datetime | None = None
    last_success_at: dt.datetime | None = None
    deadline_at: dt.datetime | None = None
    lag_seconds: int | None = None
    backlog: int | None = None
    consecutive_failures: int = 0
    error_code: str | None = None

    @property
    def healthy(self) -> bool:
        return self.status == HEALTHY

    @property
    def needs_alert(self) -> bool:
        return self.status in (STALE, MISSING)


@dataclass(frozen=True)
class BacklogHealth:
    """证据补偿队列的可读性与存量；failed 才是故障，pending 是正常积压。"""

    available: bool
    pending: int = 0
    failed: int = 0
    oldest_pending: dt.datetime | None = None
    error_code: str | None = None

    @property
    def needs_alert(self) -> bool:
        return (not self.available) or self.failed > 0


@dataclass(frozen=True)
class HealthSnapshot:
    available: bool
    generated_at: dt.datetime
    jobs: tuple[JobHealth, ...]
    error_code: str | None = None
    backlog: BacklogHealth | None = None
    log_ingest: LogIngestHealth | None = None
    log_buffer: "LogBufferHealth | None" = None

    @property
    def overall(self) -> str:
        if not self.available:
            return UNAVAILABLE
        if any(job.needs_alert for job in self.jobs):
            return STALE
        if self.backlog is not None and self.backlog.needs_alert:
            return STALE
        if self.log_ingest is not None and self.log_ingest.needs_alert:
            return STALE
        if self.log_buffer is not None and self.log_buffer.needs_alert:
            return STALE
        if any(job.status == DISABLED for job in self.jobs):
            return "degraded"
        return HEALTHY

    def alerts(self) -> tuple[JobHealth, ...]:
        return tuple(job for job in self.jobs if job.needs_alert)


def _as_dt(value) -> dt.datetime | None:
    if isinstance(value, dt.datetime):
        return value
    if isinstance(value, str) and value.strip():
        return dt.datetime.fromisoformat(value.strip().replace("Z", "+00:00"))
    return None


def _seconds_between(later: dt.datetime, earlier: dt.datetime | None) -> int | None:
    if earlier is None:
        return None
    # ES 的 @timestamp 带时区（+08:00），DB 心跳与 now 是本机 naive；两侧混用时直接相减会
    # TypeError（2026-10-26 常驻巡检真机现证）。把 naive 侧按本机时区补齐再算。
    if later.tzinfo is None and earlier.tzinfo is not None:
        later = later.astimezone()
    elif later.tzinfo is not None and earlier.tzinfo is None:
        earlier = earlier.astimezone()
    return max(0, int((later - earlier).total_seconds()))


def evaluate(rows: Iterable[Mapping], *, now: dt.datetime | None = None,
             policies: Mapping[str, JobPolicy] | None = None) -> tuple[JobHealth, ...]:
    """纯判定：DB 行 → 每个作业的健康档位。

    `rows` 的列与 `ops_job_heartbeat` 一致；未出现的必检作业 = missing（⛔ 静默略过）。
    """
    now = now or dt.datetime.now()
    policies = policies or JOB_POLICIES
    by_job = {str(row["job_id"]): row for row in rows}
    out: list[JobHealth] = []
    for job_id, policy in policies.items():
        row = by_job.get(job_id)
        if row is None:
            if not policy.required:
                continue
            out.append(JobHealth(job_id=job_id, status=MISSING, reason="not_registered"))
            continue
        enabled = bool(row.get("enabled", 1))
        heartbeat = _as_dt(row.get("last_heartbeat_at"))
        success = _as_dt(row.get("last_success_at"))
        deadline = _as_dt(row.get("deadline_at"))
        started = _as_dt(row.get("last_started_at"))
        base = dict(job_id=job_id, instance_id=row.get("instance_id"),
                    last_started_at=started, last_heartbeat_at=heartbeat,
                    last_success_at=success, deadline_at=deadline,
                    lag_seconds=_seconds_between(now, success) if success else None,
                    backlog=row.get("backlog"),
                    consecutive_failures=int(row.get("consecutive_failures") or 0),
                    error_code=row.get("last_error_code"))
        if not enabled:
            out.append(JobHealth(status=DISABLED, reason="explicitly_disabled", **base))
            continue
        if deadline is not None and deadline <= now:
            out.append(JobHealth(status=STALE, reason="deadline_exceeded", **base))
            continue
        if heartbeat is None:
            out.append(JobHealth(status=STALE, reason="no_heartbeat", **base))
            continue
        if (now - heartbeat).total_seconds() > policy.stale_after_seconds:
            out.append(JobHealth(
                status=STALE,
                reason=f"heartbeat_older_than_{policy.stale_after_seconds}s",
                **base))
            continue
        threshold = policy.alert_after_consecutive_failures
        if threshold is not None and int(row.get("consecutive_failures") or 0) >= threshold:
            # 心跳新鲜但连续失败达阈值：说明"进程活着、事情做不成"，不能算健康。
            out.append(JobHealth(
                status=STALE,
                reason=f"consecutive_failures_{int(row.get('consecutive_failures') or 0)}",
                **base))
            continue
        if success is None:
            # 有心跳但从未真正完成过预定工作：可见的"启动中/空转"，不是健康
            out.append(JobHealth(status=STALE, reason="no_successful_round", **base))
            continue
        out.append(JobHealth(status=HEALTHY, reason="heartbeat_fresh", **base))
    return tuple(out)


def _observe_backlog(db_query) -> BacklogHealth:
    """读补偿队列存量；读不到就是 unavailable（⛔ 当作 0 条）。"""
    try:
        rows = list(db_query(
            "SELECT status, COUNT(*) AS n, MIN(created_at) AS oldest"
            " FROM ops_evidence_backlog GROUP BY status", {}) or [])
    except Exception as exc:
        code = "FORBIDDEN" if "denied" in str(exc).lower() else type(exc).__name__
        return BacklogHealth(available=False, error_code=code)
    pending = failed = 0
    oldest = None
    for row in rows:
        status = str(row.get("status") or "").lower()
        count = int(row.get("n") or 0)
        if status == "pending":
            pending = count
            oldest = _as_dt(row.get("oldest"))
        elif status == "failed":
            failed = count
    return BacklogHealth(available=True, pending=pending, failed=failed, oldest_pending=oldest)


@dataclass
class LogIngestHealth:
    """L1e 集中日志断流检查：ES 里 ops-logs-* 的最新文档距 now 多久。

    2026-10-26 现证（Vector sink 停摆）：容器在跑、端口在听、无错误日志——只有"索引里
    最新一条的时间不再前进"能暴露断流。三态：未配置（不检查、如实记 not_configured）、
    正常、断流（stale=True 或 ES 读不到 ⇒ 告警）。
    """

    configured: bool = False
    available: bool = True
    docs: int | None = None
    newest_at: dt.datetime | None = None
    stale_seconds: int | None = None
    stale: bool = False
    error_code: str | None = None

    @property
    def needs_alert(self) -> bool:
        # 已配置但读不到 ES（unavailable）与超阈值断流都告警；未配置不告警（没承诺采集）
        return self.configured and (not self.available or self.stale)


@dataclass
class LogBufferHealth:
    """L1e 采集缓冲水位：Vector 磁盘缓冲超过上限 ⇒ 系统事件（断网/ES 停摆时磁盘会涨）。

    指标源是 Vector 的 Prometheus exporter（`vector_buffer_byte_size`）；未配置不检查。
    """

    configured: bool = False
    available: bool = True
    max_buffer_bytes: int | None = None
    limit_bytes: int | None = None
    over_limit: bool = False
    error_code: str | None = None

    @property
    def needs_alert(self) -> bool:
        return self.configured and (not self.available or self.over_limit)


def _default_es_fetch(url: str, timeout: float):
    import json as _json
    import urllib.request
    req = urllib.request.Request(url)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return _json.load(resp)


def _observe_log_ingest(*, now: dt.datetime, es_url: str | None,
                        index_pattern: str = "ops-logs-*",
                        stale_after_seconds: int = 900,
                        fetch=None) -> LogIngestHealth:
    """查 ES 最新文档时间；⛔ 把"读不到"当"没有日志"（那是断流，不是空）。"""
    if not es_url:
        return LogIngestHealth(configured=False)
    fetch = fetch or _default_es_fetch
    url = f"{str(es_url).rstrip('/')}/{index_pattern}/_search?size=1&sort=@timestamp:desc&track_total_hits=true"
    try:
        body = fetch(url, 3.0)
    except Exception as exc:
        return LogIngestHealth(configured=True, available=False,
                               error_code=type(exc).__name__)
    hits = (body or {}).get("hits") or {}
    total = hits.get("total")
    docs = int(total.get("value")) if isinstance(total, dict) else (int(total) if total is not None else None)
    rows = hits.get("hits") or []
    newest = None
    if rows:
        src = rows[0].get("_source") or {}
        newest = _as_dt(src.get("@timestamp"))
    stale_seconds = _seconds_between(now, newest) if newest is not None else None
    # docs=0（从未写过）不判断流：新部署的诚实空态；有文档且超阈值才断流
    stale = bool(newest is not None and stale_seconds is not None
                 and stale_seconds > stale_after_seconds)
    return LogIngestHealth(configured=True, available=True, docs=docs,
                           newest_at=newest, stale_seconds=stale_seconds, stale=stale)


def _default_metrics_fetch(url: str, timeout: float) -> str:
    import urllib.request
    req = urllib.request.Request(url)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="replace")


def _max_buffer_bytes(text: str) -> int | None:
    """从 Prometheus 文本里取 `vector_buffer_byte_size` 的最大值（多组件取最大）。"""
    import re
    vals: list[float] = []
    for m in re.finditer(r"^vector_buffer_byte_size\{[^}]*\}\s+([0-9.eE+-]+)", text, re.M):
        try:
            vals.append(float(m.group(1)))
        except ValueError:
            continue
    return int(max(vals)) if vals else None


def _observe_log_buffer(*, metrics_url: str | None, limit_mb: int,
                        fetch=None) -> LogBufferHealth:
    """查 Vector Prometheus exporter 的缓冲字节数；读不到不伪装成 0（unavailable 告警）。"""
    if not metrics_url:
        return LogBufferHealth(configured=False)
    fetch = fetch or _default_metrics_fetch
    limit_bytes = max(1, int(limit_mb)) * 1024 * 1024
    try:
        text = fetch(str(metrics_url), 3.0)
    except Exception as exc:  # noqa: BLE001 —— 采集缓冲读不到也是要告警的观测故障
        return LogBufferHealth(configured=True, available=False, limit_bytes=limit_bytes,
                               error_code=type(exc).__name__)
    max_bytes = _max_buffer_bytes(text or "")
    return LogBufferHealth(configured=True, available=True, max_buffer_bytes=max_bytes,
                           limit_bytes=limit_bytes,
                           over_limit=bool(max_bytes is not None and max_bytes > limit_bytes))


def observe_health(db_query, *, now: dt.datetime | None = None,
                   policies: Mapping[str, JobPolicy] | None = None,
                   log_es_url: str | None = None,
                   log_stale_after_seconds: int = 900,
                   log_fetch=None,
                   log_buffer_metrics_url: str | None = None,
                   log_buffer_max_mb: int = 500,
                   log_buffer_fetch=None) -> HealthSnapshot:
    """读运行账与补偿队列并判定；运行账不可用时返回 available=False（⛔ 报成全部健康）。"""
    now = now or dt.datetime.now()
    try:
        rows = list(db_query(
            "SELECT job_id, instance_id, enabled, last_started_at, last_heartbeat_at,"
            " last_success_at, deadline_at, consecutive_failures, backlog, last_error_code"
            " FROM ops_job_heartbeat", {}) or [])
    except Exception as exc:
        code = "FORBIDDEN" if "denied" in str(exc).lower() else type(exc).__name__
        return HealthSnapshot(available=False, generated_at=now, jobs=(), error_code=code)
    return HealthSnapshot(available=True, generated_at=now,
                          jobs=evaluate(rows, now=now, policies=policies),
                          backlog=_observe_backlog(db_query),
                          log_ingest=_observe_log_ingest(
                              now=now, es_url=log_es_url,
                              stale_after_seconds=log_stale_after_seconds,
                              fetch=log_fetch),
                          log_buffer=_observe_log_buffer(
                              metrics_url=log_buffer_metrics_url,
                              limit_mb=log_buffer_max_mb,
                              fetch=log_buffer_fetch))


#: 系统作业的人话名（Q-P2 标题模板；与前端/Java 兜底同一口径）。
JOB_HUMAN_LABELS: dict[str, str] = {
    "ops_ready_probe": "mall-ai 服务探活",
    "ops_alert_dispatcher": "告警派发任务",
    "ops_metrics_snapshot": "指标快照采集",
    "ops_evidence_backlog": "证据补偿队列",
    "log_ingest": "集中日志采集",
    "log_buffer": "日志采集缓冲",
    "ops_supervisor": "后台作业看护",
}

_CONSECUTIVE_FAILURES = re.compile(r"^consecutive_failures_(\d+)$")


def job_label(job_id: str) -> str:
    """作业 id → 人话名；未知作业保留 id 原文，不编造名称。"""
    return JOB_HUMAN_LABELS.get(job_id, f"系统作业 {job_id}")


def reason_text(reason: str | None) -> str:
    """英文原因码 → 中文短语；翻不出回空串（调用方退到保留原码的兜底标题）。"""
    raw = str(reason or "").strip()
    match = _CONSECUTIVE_FAILURES.match(raw)
    if match:
        return f"连续失败 {match.group(1)} 次"
    return {
        "stale": "已停摆",
        "missing": "没有心跳",
        "unavailable": "暂时不可用",
        "over_limit": "超出上限",
        "failed": "有失败待重试",
    }.get(raw, "")


def _short_time(value) -> str:
    if isinstance(value, dt.datetime):
        return value.strftime("%m-%d %H:%M:%S")
    raw = str(value or "")
    match = re.match(r"^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}:\d{2}:\d{2})", raw)
    return f"{match.group(2)}-{match.group(3)} {match.group(4)}" if match else raw


def _error_text(code: str | None) -> str:
    raw = str(code or "")
    if raw == "unreachable":
        return "连不上"
    if raw == "timeout":
        return "超时"
    if raw.startswith("http-"):
        return f"HTTP {raw[5:]}"
    return raw


def _job_title(job: JobHealth) -> str:
    label = job_label(job.job_id)
    human = reason_text(job.reason)
    return f"{label}{human}" if human else f"{label}异常（{job.status}/{job.reason}）"


def _job_summary(job: JobHealth) -> str:
    parts = [_job_title(job)]
    if job.last_success_at:
        parts.append(f"最后一次成功 {_short_time(job.last_success_at)}")
    if job.error_code:
        parts.append(f"报错：{_error_text(job.error_code)}（{job.error_code}）")
    if job.last_heartbeat_at:
        parts.append(f"最近心跳 {_short_time(job.last_heartbeat_at)}")
    return "；".join(parts)


def raise_incidents(conn, snapshot: HealthSnapshot, *, db_ops_module) -> list[tuple[str, int, bool]]:
    """把 stale/missing 写成系统类 incident（稳定指纹；重复巡检只累加 detect_count）。

    返回 `[(job_id, incident_id, created)]`。DB 写失败由调用方处理（巡检进程记录并退出非零）。
    Q-P2：标题直接写人话模板，证据 payload 带人话 summary；原始键值全部保留供技术信息。
    """
    out: list[tuple[str, int, bool]] = []
    for job in snapshot.alerts():
        incident_id, created, _ = db_ops_module.upsert_incident_with_evidence(
            conn,
            fingerprint=f"{SYSTEM_INCIDENT_PREFIX}{job.job_id}",
            incident_type=SYSTEM_INCIDENT_TYPE,
            severity=2,
            title=_job_title(job),
            evidences=((4, f"system-health:{job.job_id}:{job.status}", {
                "summary": _job_summary(job),
                "job_id": job.job_id,
                "status": job.status,
                "reason": job.reason,
                "instance_id": job.instance_id,
                "last_heartbeat_at": str(job.last_heartbeat_at),
                "last_success_at": str(job.last_success_at),
                "backlog": job.backlog,
                "consecutive_failures": job.consecutive_failures,
                "error_code": job.error_code,
            }),))
        out.append((job.job_id, incident_id, created))
    backlog = snapshot.backlog
    if backlog is not None and backlog.needs_alert:
        state = "unavailable" if not backlog.available else "failed"
        state_label = "暂时不可用" if state == "unavailable" else "有失败待重试"
        incident_id, created, _ = db_ops_module.upsert_incident_with_evidence(
            conn,
            fingerprint=f"{SYSTEM_INCIDENT_PREFIX}ops_evidence_backlog",
            incident_type=SYSTEM_INCIDENT_TYPE,
            severity=2,
            title=f"证据补偿队列{state_label}",
            evidences=((4, f"system-health:ops_evidence_backlog:{state}", {
                "summary": f"证据补偿队列{state_label}；待处理 {backlog.pending} 条，失败 {backlog.failed} 条",
                "available": backlog.available,
                "pending": backlog.pending,
                "failed": backlog.failed,
                "oldest_pending": str(backlog.oldest_pending),
                "error_code": backlog.error_code,
            }),))
        out.append(("ops_evidence_backlog", incident_id, created))
    ingest = snapshot.log_ingest
    if ingest is not None and ingest.needs_alert:
        reason = "unavailable" if not ingest.available else "stale"
        reason_label = "暂时不可用" if reason == "unavailable" else "断流"
        incident_id, created, _ = db_ops_module.upsert_incident_with_evidence(
            conn,
            fingerprint=f"{SYSTEM_INCIDENT_PREFIX}log_ingest",
            incident_type=SYSTEM_INCIDENT_TYPE,
            severity=2,
            title=f"集中日志采集{reason_label}",
            evidences=((4, f"system-health:log_ingest:{reason}", {
                "summary": f"集中日志采集{reason_label}；已有文档 {ingest.docs} 篇，最新 {_short_time(ingest.newest_at)}",
                "es_url_configured": ingest.configured,
                "available": ingest.available,
                "docs": ingest.docs,
                "newest_at": str(ingest.newest_at),
                "stale_seconds": ingest.stale_seconds,
                "stale_after_seconds": getattr(ingest, "stale_after_seconds", None),
                "error_code": ingest.error_code,
            }),))
        out.append(("log_ingest", incident_id, created))
    buffer = snapshot.log_buffer
    if buffer is not None and buffer.needs_alert:
        reason = "unavailable" if not buffer.available else "over_limit"
        reason_label = "暂时不可用" if reason == "unavailable" else "超出上限"
        incident_id, created, _ = db_ops_module.upsert_incident_with_evidence(
            conn,
            fingerprint=f"{SYSTEM_INCIDENT_PREFIX}log_buffer",
            incident_type=SYSTEM_INCIDENT_TYPE,
            severity=2,
            title=f"日志采集缓冲{reason_label}",
            evidences=((4, f"system-health:log_buffer:{reason}", {
                "summary": f"日志采集缓冲{reason_label}；当前 {buffer.max_buffer_bytes} 字节，上限 {buffer.limit_bytes} 字节",
                "metrics_url_configured": buffer.configured,
                "available": buffer.available,
                "max_buffer_bytes": buffer.max_buffer_bytes,
                "limit_bytes": buffer.limit_bytes,
                "over_limit": buffer.over_limit,
                "error_code": buffer.error_code,
            }),))
        out.append(("log_buffer", incident_id, created))
    return out


def recovery_keys(snapshot: HealthSnapshot) -> tuple[tuple[str, str], ...]:
    """本轮需要补恢复证据的键：健康作业 + 可读且 failed=0 的补偿队列。"""
    keys: list[tuple[str, str]] = []
    for job in snapshot.jobs:
        if job.healthy:
            keys.append((job.job_id, f"status={job.status}"))
    backlog = snapshot.backlog
    if backlog is not None and backlog.available and backlog.failed == 0:
        keys.append(("ops_evidence_backlog", f"failed=0;pending={backlog.pending}"))
    ingest = snapshot.log_ingest
    if ingest is not None and ingest.configured and ingest.available and not ingest.stale and (ingest.docs or 0) > 0:
        keys.append(("log_ingest", f"stale=0;docs={ingest.docs}"))
    buffer = snapshot.log_buffer
    if buffer is not None and buffer.configured and buffer.available and not buffer.over_limit:
        keys.append(("log_buffer", f"buffer_bytes={buffer.max_buffer_bytes};limit={buffer.limit_bytes}"))
    return tuple(keys)


def append_recovery_evidence(reader_query, writer_conn, snapshot: HealthSnapshot, *,
                             db_ops_module, now: dt.datetime | None = None) -> list[tuple[str, int]]:
    """给仍在活动状态的同一系统事件补一条恢复证据；不改状态、不自动关单。

    `reader_query(sql, params)` 走 ops_reader（有 `ops_incident` 全表 SELECT）；
    证据写入走 `db_ops.append_evidence`（ops_writer 的 G-22 授权）。
    """
    now = now or snapshot.generated_at
    statuses = ", ".join(str(int(s)) for s in ops_rules.ACTIVE_STATUSES)
    out: list[tuple[str, int]] = []
    for key, note in recovery_keys(snapshot):
        fingerprint = f"{SYSTEM_INCIDENT_PREFIX}{key}"
        # 同一 incident 只补一条恢复证据：稳定 reference_id + NOT EXISTS，⛔ 每轮巡检都追加
        reference = f"system-health:{key}:recovered"
        rows = list(reader_query(
            "SELECT i.id FROM ops_incident i WHERE i.fingerprint = %s"
            f" AND i.status IN ({statuses})"
            " AND NOT EXISTS (SELECT 1 FROM ops_incident_evidence e"
            "  WHERE e.incident_id = i.id AND e.source_type = 4 AND e.reference_id = %s)"
            " ORDER BY i.id DESC LIMIT 1", (fingerprint, reference)) or [])
        if not rows:
            continue
        incident_id = int(rows[0]["id"])
        db_ops_module.append_evidence(
            writer_conn,
            incident_id=incident_id,
            source_type=4,
            reference_id=reference,
            payload={"summary": f"{job_label(key)}已恢复",
                     "job_id": key, "status": "healthy", "note": note,
                     "recovered_at": now.isoformat()},
            observed_at=now,
            collected_by="ops_health")
        out.append((key, incident_id))
    return out


def is_system_incident(fingerprint: str | None) -> bool:
    """系统类事件不参与自动诊断（防止"诊断坏了→自己诊断自己"）。"""
    return bool(fingerprint) and str(fingerprint).startswith(SYSTEM_INCIDENT_PREFIX)


def open_health_store(settings):
    """按 Settings 的库参数开一个 writer 心跳连接；不可用返回 None（作业照常跑）。

    失败必须留痕：静默 None 会让「作业明明在跑、运行账却报 missing」无从定位（2026-10-26 现证）。
    """
    try:
        from app import db_ops
        cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                       database=settings.ops_db_name)
        return db_ops.JobHealthStore(db_ops.open_writer(cfg))
    except Exception as exc:  # noqa: BLE001 —— 心跳是独立观测数据，失败不阻塞作业
        LOGGER.warning("任务运行账不可用（心跳不写）：%s: %s", type(exc).__name__, exc)
        return None
