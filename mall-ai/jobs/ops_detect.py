# -*- coding: utf-8 -*-
"""MallOps 检测作业（CLI 单轮 `python -m jobs.ops_detect`；常驻调度 `jobs/ops_detect_daemon.py`）。

一跑做三件事：扫库（`ops_reader` 白名单 SQL）→ A1 规则走主动查单三分流（判定语义与 Java 侧
`AlipayServiceImpl.query` 一致：TRADE_SUCCESS + 金额相符才算真实异常）→ 建/归并 incident
并附首批证据（`ops_writer`）。

约束：单轮 CLI 与常驻调度共用 `sweep`；SQL 规则按 keyset 游标分页，事件/证据/游标同事务；查单失败/通道不可用记为扫描失败，不建事件（fail-closed）。

RuleReport 各计数字段的含义：
- `scanned/hits`：SQL 扫到的行数 / 逐行处理的行数；
- `created/merged`：新建事件数 / 归并进既有事件的条数；
- `normal`：分流判为正常（等待付款、已关闭）的条数；
- `unknown`：判为 unknown 的行（非判定态、金额不可确认——不算异常，也不写"已修复"）；
- `failed`：查单失败/通道不可用的条数（连续失败的告警走日志）。
`status='failed'` 只在规则自身的 SQL/取数抛异常时出现（与上面的 `failed` 计数是两回事）。
"""

from __future__ import annotations

import argparse
import datetime as dt
import os
import sys
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from uuid import uuid4

import httpx

from app import db_ops, ops_metric_rules, ops_rules
from app.ops_rules import RULES, RULES_BY_ID, Rule

#: 规则集版本：规则 SQL/判定语义变更时 +1；游标按版本重置，⛔ 混版续扫
RULE_SET_VERSION = "2026-10-24"

#: 单次主动查单的超时上限（秒），用于尽快失败而不是拖慢整轮扫描
QUERY_TIMEOUT = 5.0


# ---------------------------------------------------------------------------
# 分流判定（纯函数，不涉及 IO，可独立测试）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class Verdict:
    kind: str                      # anomaly / normal / unknown
    incident_type: str | None = None
    severity: int | None = None
    reason: str = ""


def classify(trade_status: str | None, channel_amount, local_pay_amount) -> Verdict:
    """三分流判定：语义对齐 Java 侧 `AlipayServiceImpl.query`，金额比较用 Decimal 不用浮点。"""
    if trade_status == "TRADE_SUCCESS":
        try:
            got = None if channel_amount is None else Decimal(str(channel_amount))
            want = None if local_pay_amount is None else Decimal(str(local_pay_amount))
        except (InvalidOperation, TypeError, ValueError):
            return Verdict("unknown", reason="金额不可解析")
        if got is None or want is None:
            return Verdict("unknown", reason="金额不可确认")
        if got == want:
            return Verdict("anomaly", "PAY_ORDER_MISMATCH", 2, "通道已成功但本地未入账")
        return Verdict("anomaly", "PAY_AMOUNT_MISMATCH", 1, f"通道 {got} ≠ 应付 {want}")
    if trade_status in ("WAIT_BUYER_PAY", "TRADE_CLOSED"):
        return Verdict("normal", reason=f"正常态：{trade_status}")
    return Verdict("unknown", reason=f"非判定态：{trade_status}")


@dataclass(frozen=True)
class QueryFact:
    """主动查单返回的一条事实。`ok=False` 表示通道不可用/查不到，计入失败而不是建事件。"""
    ok: bool
    trade_status: str | None = None
    amount: str | None = None
    channel: str | None = None
    queried_at: str | None = None
    detail: str = ""


# ---------------------------------------------------------------------------
# 报告与执行
# ---------------------------------------------------------------------------

@dataclass
class RuleReport:
    rule_id: str
    status: str = "ok"      # ok / zero_requests / low_traffic / alias / needs_grant / unsupported / failed
    scanned: int = 0
    hits: int = 0
    created: int = 0
    merged: int = 0
    normal: int = 0
    unknown: int = 0
    failed: int = 0
    evidence: int = 0
    pages: int = 0
    note: str = ""


@dataclass
class Report:
    rules: list[RuleReport] = field(default_factory=list)
    backlog: "BacklogReport | None" = None   # 证据补偿队列读数（compensate=True 时才有）

    def by_rule(self, rule_id: str) -> RuleReport | None:
        for rr in self.rules:
            if rr.rule_id == rule_id:
                return rr
        return None

    def total(self, attr: str) -> int:
        return sum(getattr(rr, attr) for rr in self.rules)


def _rule_params(rule: Rule, params: dict) -> dict:
    missing = [name for name in rule.params if name not in params]
    if missing:
        raise KeyError(f"{rule.rule_id} 缺参数 {missing}（检测阈值应在 mall.ops.detect.* 配齐）")
    return {name: params[name] for name in rule.params}


def _title(rule: Rule, row: dict) -> str:
    class _Tolerant(dict):
        def __missing__(self, key):  # noqa: D105 - 行里缺列时返回占位标记，不抛错
            return f"?{key}?"

    try:
        return rule.title_tpl.format_map(_Tolerant(row))
    except Exception:
        return f"{rule.rule_id} {rule.incident_type}"


def _evidence_snapshot_row(rule: Rule, row: dict) -> tuple[int, str, dict]:
    """DB_SNAPSHOT 证据：源表 + 主键引用 + 整行快照。证据里存快照而不是"事后再去查"的引用，
    因为源行随时可能被改。"""
    key = row.get(rule.key_field)
    return 1, f"{rule.object_name}:{key}", {"summary": _title(rule, row),
                                            "rule": rule.rule_id, "row": row}


def _process_hit(rule: Rule, row: dict, portal_query, writer,
                 rr: RuleReport, dry_run: bool, manage_transaction: bool = True) -> None:
    fp = ops_rules.fingerprint(rule, row)
    if rule.rule_id == "A1":
        order_id, order_sn = int(row["id"]), row.get("order_sn")
        fact = portal_query(order_id, order_sn)
        if fact is None or not fact.ok:
            rr.failed += 1
            rr.note = (fact.detail if fact else "查单无返回")[:120]
            return
        verdict = classify(fact.trade_status, fact.amount, row.get("pay_amount"))
        if verdict.kind == "normal":
            rr.normal += 1
            return
        if verdict.kind == "unknown":
            rr.unknown += 1
            rr.note = verdict.reason[:120]
            return
        incident_type, severity = verdict.incident_type, verdict.severity
        if incident_type == "PAY_AMOUNT_MISMATCH":
            title = f"金额不一致：订单 {order_sn} 通道 {fact.amount} ≠ 本地应付 {row.get('pay_amount')}"
        else:
            title = f"支付迟到：订单 {order_sn} 通道已成功（{fact.amount}）但本地仍待支付"
        evidences = [
            _evidence_snapshot_row(rule, row),
            (2, f"GET /internal/ops/payments/active-query?orderSn={order_sn}&orderId={order_id}",
             {"summary": f"支付渠道查单：{fact.trade_status}，金额 {fact.amount}（订单 {order_sn}）",
              "trade_status": fact.trade_status, "amount": fact.amount,
              "channel": fact.channel, "queried_at": fact.queried_at}),
        ]
    else:
        incident_type, severity = rule.incident_type, rule.severity
        title = _title(rule, row)
        evidences = [_evidence_snapshot_row(rule, row)]

    if dry_run:
        rr.note = "dry-run（未落库）"
        return
    # L1a：事件 upsert 与证据补齐在同一个过程事务里；归并分支也补证据（按引用幂等）
    _incident_id, created, evidence_inserted = db_ops.upsert_incident_with_evidence(
        writer, fingerprint=fp, incident_type=incident_type, severity=severity, title=title,
        order_id=int(row["id"]) if rule.object_name == "oms_order" else
        (int(row["order_id"]) if "order_id" in row else None),
        order_sn=row.get("order_sn"), evidences=evidences,
        manage_transaction=manage_transaction)
    rr.evidence += evidence_inserted
    if created:
        rr.created += 1
    else:
        rr.merged += 1


def _paged_sql(rule: Rule) -> str:
    """在规则 SQL 的 ORDER BY 前注入 keyset 条件；规则 SQL 均为单表/已限定列，cursor_field 由注册表给定。"""
    sql = rule.sql or ""
    if "%(cursor)s" in sql:
        return sql
    clause = f" AND {rule.cursor_field} > %(cursor)s AND {rule.cursor_field} <= %(upper)s"
    return sql.replace(" ORDER BY", clause + " ORDER BY", 1)


def _upper_bound(reader, rule: Rule) -> int:
    """本轮固化上界 = 对象表当前最大 id；之后插入的新行留给下一轮。"""
    rows = db_ops.scan(reader, f"SELECT COALESCE(MAX(id), 0) AS max_id FROM {rule.object_name}", {})
    return int(rows[0]["max_id"]) if rows else 0


def _run_sql_paged(rule: Rule, reader, writer, portal_query, rr: RuleReport,
                   params: dict, dry_run: bool, cursor_store) -> None:
    """keyset 分页扫完一条 SQL 规则：游标与命中写同事务；失败页不推进游标。"""
    state = cursor_store.load(rule.rule_id)
    if state.get("rule_version") != cursor_store.rule_version:
        cursor, upper, scan_id = 0, 0, uuid4().hex
    else:
        cursor = int(state.get("cursor_key") or 0)
        upper = int(state.get("upper_bound") or 0)
        scan_id = state.get("scan_id") or uuid4().hex
    if upper == 0:
        upper = _upper_bound(reader, rule)
        if cursor > upper:   # 表被清理/回滚过：从头上重扫，避免游标悬空
            cursor = 0
    if rule.rescan and upper > 0 and cursor >= upper:
        # 上一轮已扫完：可变状态规则回到头部重新覆盖（老对象可能刚刚满足时间阈值）
        cursor, scan_id = 0, uuid4().hex
    batch = max(1, int(params.get("batch") or 200))
    while True:
        page_params = {**params, "cursor": cursor, "upper": upper}
        rows = list(db_ops.scan(reader, _paged_sql(rule), page_params) or [])
        if not rows:
            writer.begin()
            try:
                cursor_store.save(rule.rule_id, cursor_key=upper, upper_bound=0, scan_id=scan_id)
                writer.commit()
            except Exception:
                writer.rollback()
                raise
            return
        writer.begin()
        try:
            for row in rows:
                rr.scanned += 1
                rr.hits += 1
                _process_hit(rule, row, portal_query, writer, rr, dry_run,
                             manage_transaction=False)
            last = int(rows[-1][rule.cursor_field.split(".")[-1]])
            finished = len(rows) < batch or last >= upper
            cursor_store.save(rule.rule_id,
                              cursor_key=(upper if finished else last),
                              upper_bound=(0 if finished else upper),
                              scan_id=scan_id)
            writer.commit()
        except Exception:
            writer.rollback()
            raise
        rr.pages += 1
        cursor = max(cursor, last)
        if finished:
            return


_METRIC_SNAPSHOT_SQL = (
    "SELECT id, observation_id, observed_at, object_id, completeness, error_code, metrics"
    " FROM ("
    "   SELECT id, observation_id, observed_at, object_id, completeness, error_code, metrics,"
    "          ROW_NUMBER() OVER (PARTITION BY object_id ORDER BY observed_at DESC, id DESC)"
    "            AS snapshot_rank"
    "   FROM ops_observation_snapshot"
    "   WHERE source = 'jvm'"
    " ) ranked"
    " WHERE snapshot_rank <= 2"
    " ORDER BY object_id, observed_at DESC, id DESC"
)


def _run_metric_rule(rule: Rule, reader, writer, portal_query, rr: RuleReport,
                     dry_run: bool) -> None:
    """按快照 object_id 分组执行 C-P3 规则；缺项/陈旧/重置均失败关闭。"""
    snapshots = db_ops.scan(reader, _METRIC_SNAPSHOT_SQL, {})
    grouped = {}
    for snapshot in snapshots:
        grouped.setdefault(str(snapshot.get("object_id") or ""), []).append(snapshot)
    if not grouped:
        grouped[""] = []
    rr.scanned = len(grouped)

    for object_id in sorted(grouped):
        decision = ops_metric_rules.evaluate(rule, grouped[object_id])
        _record_metric_decision(rule, decision, writer, portal_query, rr, dry_run)


def _record_metric_decision(rule: Rule, decision, writer, portal_query, rr: RuleReport,
                            dry_run: bool) -> None:
    if decision.state == ops_metric_rules.FIRING:
        rr.hits += 1
        rr.note = decision.reason
        if decision.row is not None:
            try:
                _process_hit(rule, decision.row, portal_query, writer, rr, dry_run)
            except Exception as exc:
                rr.failed += 1
                rr.note = f"{decision.reason}; {type(exc).__name__}: {exc}"
        return
    if decision.state == ops_metric_rules.CLEAR:
        rr.note = decision.reason
        return
    if decision.state == ops_metric_rules.ZERO_REQUESTS:
        if rr.status == "ok":
            rr.status = decision.state
        rr.note = decision.reason
        return
    if decision.state == ops_metric_rules.LOW_TRAFFIC:
        if rr.status != "failed":
            rr.status = decision.state
        rr.note = decision.reason
        return
    rr.status = "failed"
    rr.note = decision.reason


def run_detection(reader, writer, portal_query, *, stock_anomalies=None,
                  seckill_mismatches=None,
                  rule_ids: list[str] | None = None, params: dict | None = None,
                  dry_run: bool = False, cursor_store=None,
                  compensate: bool = False,
                  rules: tuple[Rule, ...] | None = None) -> Report:
    """扫一轮库。回调约定：`portal_query(order_id, order_sn) -> QueryFact` 主动查单；
    `stock_anomalies() -> list[dict]` 与 `seckill_mismatches() -> list[dict]` 分别是 C1/C2 规则的
    HTTP 取数器，未传入时对应规则记为 failed。
    `compensate=True`：规则跑完后执行证据补偿阶段（缺证事件入队 + 批量补齐）；dry-run 不跑。
    `rules`：默认用注册表 `RULES`，仅供测试注入假规则（例如 `source_kind=metric` 的未实现来源）。"""
    registry = tuple(rules) if rules is not None else RULES
    if rule_ids:
        known_ids = {r.rule_id for r in registry}
        unknown_ids = set(rule_ids) - known_ids
        if unknown_ids:
            raise ValueError(f"未知规则：{sorted(unknown_ids)}（注册表只有 {sorted(known_ids)}）")
    selected = [r for r in registry if rule_ids is None or r.rule_id in rule_ids]
    params = dict(params or {})
    report = Report()
    for rule in selected:
        rr = RuleReport(rule.rule_id)
        report.rules.append(rr)
        if rule.source == "alias":
            rr.status = "alias"
            rr.note = f"检测面 = {rule.alias_of}（{rule.impl_ref[:60]}…）"
            continue
        if rule.source == "needs_grant":
            rr.status = "needs_grant"
            rr.note = rule.impl_ref
            continue
        kind = ops_rules.source_kind_of(rule)
        if kind not in ops_rules.EXECUTABLE_SOURCE_KINDS:
            # C-P1：来源分派先落地、执行器后补。未实现的来源必须显式出现，⛔ 不能静默当成 ok，
            # 也不能掉进下面的 SQL 分支被当成"取数失败"。
            rr.status = "unsupported"
            rr.note = (f"来源 {kind} 暂无执行器（本轮只有 sql/http）；"
                       f"window_seconds={rule.window_seconds} threshold={rule.threshold}")
            continue
        if kind == "metric":
            try:
                _run_metric_rule(rule, reader, writer, portal_query, rr, dry_run)
            except Exception as exc:
                rr.status = "failed"
                rr.note = f"{type(exc).__name__}: {exc}"
            continue
        if rule.source == "sql" and cursor_store is not None:
            try:
                _run_sql_paged(rule, reader, writer, portal_query, rr, params, dry_run,
                               cursor_store)
            except Exception as exc:
                rr.status = "failed"
                rr.note = f"{type(exc).__name__}: {exc}"
            continue
        try:
            if rule.source == "http":
                fetcher = {"C1": stock_anomalies, "C2": seckill_mismatches,
                           "E3": rabbitmq_dlq}.get(rule.rule_id)
                if fetcher is None:
                    rr.status = "failed"
                    rr.note = "未接 http 取数器（admin 面缺席）"
                    continue
                rows = fetcher()
            else:
                rows = db_ops.scan(reader, rule.sql or "", _rule_params(rule, params))
        except Exception as exc:
            rr.status = "failed"
            rr.note = f"{type(exc).__name__}: {exc}"
            continue
        rr.scanned = len(rows)
        for row in rows:
            rr.hits += 1
            try:
                _process_hit(rule, row, portal_query, writer, rr, dry_run)
            except Exception as exc:
                rr.failed += 1
                rr.note = f"{type(exc).__name__}: {exc}"
    if compensate and not dry_run:
        report.backlog = BacklogReport()
        compensate_evidence_backlog(reader, writer, portal_query, report.backlog)
    return report


# ---------------------------------------------------------------------------
# 证据补偿队列（L1a）：历史缺证据 / 跨源证据的可恢复补齐
# ---------------------------------------------------------------------------

#: 每轮补偿处理的任务上限（有界批次；积压按轮消化，⛔ 单轮无界）
BACKLOG_DRAIN_LIMIT = 20

#: 跨源补证 = 支付不一致族事件（缺通道读数就说不清结论），可重查通道补齐
_CHANNEL_BACKFILL_TYPES = ("PAY_ORDER_MISMATCH", "PAY_AMOUNT_MISMATCH")


@dataclass
class BacklogReport:
    """补偿队列一轮的执行读数；`failed 存量 > 0` 或 `pending 持续增长` 是告警读数。"""

    enqueued: int = 0        # 本轮新入队（幂等去重后的净增）
    done: int = 0            # 本轮补齐完成
    retried: int = 0         # 通道仍不可用 ⇒ attempts+1 留 PENDING 下轮再试
    failed_now: int = 0      # 本轮达到尝试上限转 FAILED
    pending: int = 0         # drain 后的 PENDING 存量
    failed: int = 0          # drain 后的 FAILED 存量（告警读数）
    status: str = "ok"       # ok / failed（队列读写自身异常，⛔ 用 exit 0 掩盖）
    note: str = ""

    def as_summary(self) -> str:
        return (f"enqueued={self.enqueued} done={self.done} retried={self.retried}"
                f" failed_now={self.failed_now} | 存量 pending={self.pending}"
                f" failed={self.failed}")


def decide_backfill_kind(incident_type: str | None, order_sn: str | None) -> str:
    """缺证事件补哪种：支付不一致族且带 order_sn ⇒ 跨源补证（重查通道）；其余 ⇒ 缺证审计记录。

    ⛔ 不给非支付事件编造证据：库存/售后等历史事件源行不可重建，如实落一条 AUDIT 缺证记录
    （说明"该事件缺原始证据"），而不是拿现在的状态冒充当时。
    """
    if (incident_type or "") in _CHANNEL_BACKFILL_TYPES and (order_sn or "").strip():
        return "channel_backfill"
    return "gap_audit"


def _gap_evidence_key(incident_id: int) -> str:
    return f"gap:{int(incident_id)}"


def enqueue_incident_gaps(reader, writer, br: BacklogReport, *, limit: int = 200) -> None:
    """扫「无证据事件」（含历史遗留）幂等入队；evidence_key 去重 ⇒ 重复扫不翻倍。"""
    rows = db_ops.find_incidents_without_evidence(reader, limit=limit)
    for row in rows:
        kind = decide_backfill_kind(row.get("type"), row.get("order_sn"))
        source_type, reference = (2, f"channel-backlog:{row.get('order_sn')}") \
            if kind == "channel_backfill" else (4, f"backlog-gap:{int(row['id'])}")
        enqueued = db_ops.enqueue_evidence_backlog(
            writer, evidence_key=_gap_evidence_key(row["id"]), incident_id=int(row["id"]),
            kind=kind, source_type=source_type, reference_id=reference,
            payload={"kind": kind, "incident_type": row.get("type"),
                     "order_id": row.get("order_id"), "order_sn": row.get("order_sn"),
                     "queued_at": dt.datetime.now().isoformat(timespec="seconds")})
        if enqueued:
            br.enqueued += 1


def _drain_one(writer, entry: dict, portal_query) -> tuple[str, str]:
    """补齐一条任务；返回 `(结果, 说明)`，结果 ∈ DONE / RETRIED / FAILED_NOW。

    通道重查放在事务**外**（⛔ 网络等待占着写事务）；写证据与状态推进同事务，要么都落要么都不落。
    通道不可用 → attempts+1（达上限转 FAILED）：⛔ 无限重试把通道故障放大成永久积压。
    """
    payload = db_ops._json_object(entry.get("payload"))
    kind = str(payload.get("kind") or entry.get("kind") or "")
    if kind == "channel_backfill":
        order_id, order_sn = payload.get("order_id"), payload.get("order_sn")
        if not order_id or not (order_sn or "").strip():
            status = db_ops.mark_evidence_backlog(writer, entry_id=int(entry["id"]),
                                                  ok=False, error="payload 缺 order_id/order_sn")
            return ("FAILED_NOW" if status == "FAILED" else "RETRIED"), "payload 缺 order_id/order_sn"
        fact = portal_query(int(order_id), str(order_sn))
        if fact is None or not fact.ok:
            detail = (fact.detail if fact else "查单无返回")[:120]
            status = db_ops.mark_evidence_backlog(writer, entry_id=int(entry["id"]),
                                                  ok=False, error=detail)
            return ("FAILED_NOW" if status == "FAILED" else "RETRIED"), detail
        writer.begin()
        try:
            db_ops.append_evidence(
                writer, incident_id=int(entry["incident_id"]), source_type=2,
                reference_id=f"GET /internal/ops/payments/active-query?orderSn={order_sn}",
                payload={"summary": f"支付渠道查单：{fact.trade_status}，金额 {fact.amount}（订单 {order_sn}）",
                         "trade_status": fact.trade_status, "amount": fact.amount,
                         "channel": fact.channel, "queried_at": fact.queried_at,
                         "backfill": True, "evidence_key": entry.get("evidence_key")})
            status = db_ops.mark_evidence_backlog(writer, entry_id=int(entry["id"]),
                                                  ok=True, manage_transaction=False)
            writer.commit()
            return ("DONE" if status == "DONE" else "RETRIED"), ""
        except Exception:
            writer.rollback()
            raise
    # gap_audit：历史事件源行不可重建，如实落 AUDIT 缺证记录（⛔ 拿当前状态冒充当时快照）
    writer.begin()
    try:
        db_ops.append_evidence(
            writer, incident_id=int(entry["incident_id"]), source_type=4,
            reference_id=str(entry.get("reference_id") or f"backlog-gap:{entry['incident_id']}"),
            payload={"summary": "历史事件缺少证据：原始证据不可重建，本条为缺证审计记录",
                     "reason": "incident_without_evidence", "queued_at": payload.get("queued_at"),
                     "note": "历史缺证补偿：原始证据不可重建，本条为缺证审计记录"})
        status = db_ops.mark_evidence_backlog(writer, entry_id=int(entry["id"]),
                                              ok=True, manage_transaction=False)
        writer.commit()
        return ("DONE" if status == "DONE" else "RETRIED"), ""
    except Exception:
        writer.rollback()
        raise


def compensate_evidence_backlog(reader, writer, portal_query, br: BacklogReport, *,
                                drain_limit: int = BACKLOG_DRAIN_LIMIT) -> None:
    """补偿一轮：先入队缺证事件，再按批次补齐；队列自身异常记 `status=failed`（⛔ 掩盖成 ok）。"""
    try:
        enqueue_incident_gaps(reader, writer, br)
        entries = db_ops.load_evidence_backlog(writer, limit=drain_limit)
    except Exception as exc:
        br.status = "failed"
        br.note = f"{type(exc).__name__}: {exc}"[:120]
        return
    for entry in entries:
        try:
            outcome, note = _drain_one(writer, entry, portal_query)
        except Exception as exc:
            # 补证失败：独立短事务推进 attempts（达上限转 FAILED），原错误留 last_error
            try:
                status = db_ops.mark_evidence_backlog(writer, entry_id=int(entry["id"]),
                                                      ok=False, error=f"{type(exc).__name__}: {exc}")
                outcome = "FAILED_NOW" if status == "FAILED" else "RETRIED"
                note = f"{type(exc).__name__}"
            except Exception as mark_exc:
                br.status = "failed"
                br.note = f"mark 失败：{type(mark_exc).__name__}"[:120]
                return
        if outcome == "DONE":
            br.done += 1
        elif outcome == "RETRIED":
            br.retried += 1
        else:
            br.failed_now += 1
            br.note = (br.note or note)[:120]
    try:
        status = db_ops.evidence_backlog_status(writer)
        br.pending = int(status.get("pending") or 0)
        br.failed = int(status.get("failed") or 0)
    except Exception as exc:
        br.status = "failed"
        br.note = f"读存量失败：{type(exc).__name__}"[:120]


# ---------------------------------------------------------------------------
# 真实取数器（HTTP）
# ---------------------------------------------------------------------------

def http_query_fact(http: httpx.Client, portal_base: str, internal_token: str,
                    order_id: int, order_sn: str) -> QueryFact:
    """调 portal 的主动查单内部接口 `GET /internal/ops/payments/active-query`
    （portal 侧为 local 桩，不真实请求支付通道）。网络异常、HTTP 非 200、业务 code 非 200
    都收敛成 `ok=False`，由调用方计入失败而不是中断整轮扫描。"""
    try:
        resp = http.get(f"{portal_base.rstrip('/')}/internal/ops/payments/active-query",
                        params={"orderSn": order_sn, "orderId": order_id},
                        headers={"X-Mall-Internal-Token": internal_token},
                        timeout=QUERY_TIMEOUT)
    except httpx.HTTPError as exc:
        return QueryFact(ok=False, detail=f"{type(exc).__name__}: {exc}")
    if resp.status_code != 200:
        return QueryFact(ok=False, detail=f"HTTP {resp.status_code}")
    body = resp.json()
    if body.get("code") != 200:
        return QueryFact(ok=False, detail=f"code={body.get('code')}:{body.get('message')}")
    data = body.get("data") or {}
    return QueryFact(ok=True, trade_status=data.get("trade_status"), amount=data.get("amount"),
                     channel=data.get("channel"), queried_at=data.get("queried_at"))


#: RabbitMQ 管理口（HTTP API）缺省落点与凭据变量名——凭据只走环境变量，⛔ 进文件/代码/日志。
RABBITMQ_MGMT_URL_ENV = "MALL_OPS_RABBITMQ_MGMT_URL"
RABBITMQ_USER_ENV = "MALL_OPS_RABBITMQ_USER"
RABBITMQ_PASSWORD_ENV = "MALL_OPS_RABBITMQ_PASSWORD"
DEFAULT_RABBITMQ_MGMT_URL = "http://127.0.0.1:15672"
#: 刻意无消费者的死信队列（Plan1/08 C-3/E-2）——只盯这两条，别把业务队列的瞬时深度当积压。
DLQ_QUEUES = ("mall.order.cancel.failed", "mall.seckill.cancel.failed")


def http_rabbitmq_dlq(http: httpx.Client, *, base_url: str, user: str, password: str) -> list[dict]:
    """读 RabbitMQ 管理口 `/api/queues`，返回**已积压**的死信行（只读 GET；E3 取数器）。

    只认 `DLQ_QUEUES` 里 messages>0 的队列，健康队列不返回（与 C1/C2「只回异常行」同口径）；
    管理口应答里缺的队列按 0 处理（队列未声明 = 无积压，不是故障）。
    """
    resp = http.get(f"{base_url.rstrip('/')}/api/queues", auth=(user, password))
    resp.raise_for_status()
    by_name = {q.get("name"): int(q.get("messages") or 0) for q in resp.json()}
    return [{"queue": name, "messages": by_name[name]}
            for name in DLQ_QUEUES if by_name.get(name, 0) > 0]


def http_stock_anomalies(http: httpx.Client, admin_base: str, internal_token: str) -> list[dict]:
    """调 admin 现成的只读对账接口 `GET /internal/stock/anomalies`（C1 规则），
    复用其库存异常检测，不在这里重写比对 SQL。"""
    resp = http.get(f"{admin_base.rstrip('/')}/internal/stock/anomalies",
                    headers={"X-Mall-Internal-Token": internal_token}, timeout=QUERY_TIMEOUT)
    resp.raise_for_status()
    body = resp.json()
    if body.get("code") != 200:
        raise RuntimeError(f"anomalies 非 200：code={body.get('code')}:{body.get('message')}")
    return list(body.get("data") or [])


def http_seckill_mismatches(http: httpx.Client, admin_base: str, internal_token: str) -> list[dict]:
    """调 admin 的只读对账接口 `GET /internal/seckill/stock/mismatches`（C2 规则），
    复用其库存比对结果，不在这里重写比对逻辑。"""
    resp = http.get(f"{admin_base.rstrip('/')}/internal/seckill/stock/mismatches",
                    headers={"X-Mall-Internal-Token": internal_token}, timeout=QUERY_TIMEOUT)
    resp.raise_for_status()
    body = resp.json()
    if body.get("code") != 200:
        raise RuntimeError(f"seckill mismatches 非 200：code={body.get('code')}:{body.get('message')}")
    return list(body.get("data") or [])


# ---------------------------------------------------------------------------
# 一轮检测（CLI / 常驻调度共用）
# ---------------------------------------------------------------------------

def sweep(settings, *, rule_ids: list[str] | None = None, dry_run: bool = False,
          limit: int | None = None) -> Report:
    """一轮完整检测：reader/writer + HTTP 取数器 + keyset 游标（dry-run 不推进游标）。"""
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    params = {
        "grace": settings.ops_detect_grace_minutes,
        "timeout": settings.ops_detect_timeout_minutes,
        "overdue_days": settings.ops_detect_return_overdue_days,
        "unknown_hours": settings.ops_detect_refund_unknown_hours,
        "threshold": settings.ops_detect_low_stock_threshold,
        "dup_window": settings.ops_detect_dup_window_seconds,
        "sla_days": settings.ops_detect_unshipped_sla_days,
        "batch": limit or settings.ops_detect_batch,
    }
    reader = db_ops.open_reader(cfg)
    writer = db_ops.open_writer(cfg)
    try:
        with httpx.Client(trust_env=False) as http:
            def portal_query(order_id: int, order_sn: str) -> QueryFact:
                return http_query_fact(http, settings.portal_base_url,
                                       settings.internal_token, order_id, order_sn)

            def stock_anomalies() -> list[dict]:
                if not settings.admin_base_url:
                    raise RuntimeError("未配 mall.ai.admin.base-url ⇒ C1 取数器缺席")
                return http_stock_anomalies(http, settings.admin_base_url, settings.internal_token)

            def rabbitmq_dlq() -> list[dict]:
                base = os.environ.get(RABBITMQ_MGMT_URL_ENV, DEFAULT_RABBITMQ_MGMT_URL)
                user = os.environ.get(RABBITMQ_USER_ENV, "")
                password = os.environ.get(RABBITMQ_PASSWORD_ENV, "")
                if not user or not password:
                    raise RuntimeError("未配置 MALL_OPS_RABBITMQ_USER/PASSWORD ⇒ E3 取数器缺席"
                                       "（管理口凭据只走环境变量）")
                return http_rabbitmq_dlq(http, base_url=base, user=user, password=password)

            def seckill_mismatches() -> list[dict]:
                if not settings.admin_base_url:
                    raise RuntimeError("未配 mall.ai.admin.base-url ⇒ C2 取数器缺席")
                return http_seckill_mismatches(http, settings.admin_base_url, settings.internal_token)

            return run_detection(
                reader, writer, portal_query,
                stock_anomalies=stock_anomalies, seckill_mismatches=seckill_mismatches,
                rule_ids=rule_ids, params=params, dry_run=dry_run,
                cursor_store=None if dry_run else db_ops.DetectCursorStore(writer, RULE_SET_VERSION),
                compensate=not dry_run)
    finally:
        reader.close()
        writer.close()


# ---------------------------------------------------------------------------
# CLI 入口（手动单次；常驻调度见 jobs/ops_detect_daemon.py）
# ---------------------------------------------------------------------------

def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(
        description="MallOps 检测器（手动单次；A1 走主动查单三分流，查单失败不建事件）")
    ap.add_argument("--rule", action="append", default=None,
                    help="只跑指定规则（可重复）；缺省跑全部十六格")
    ap.add_argument("--dry-run", action="store_true", help="只扫只判，不落库")
    ap.add_argument("--limit", type=int, default=None, help="覆盖单规则批次上限（mall.ops.detect.batch）")
    args = ap.parse_args(argv)

    from app.config import load_settings
    report = sweep(load_settings(), rule_ids=args.rule, dry_run=args.dry_run, limit=args.limit)

    print(f"[m3] 检测完成（dry-run={args.dry_run}）")
    for rr in report.rules:
        flag = "" if rr.status in ("ok", "zero_requests", "low_traffic", "alias", "needs_grant") \
            else f" 🔴{rr.status}"
        print(f"[m3] {rr.rule_id:<3} {rr.status:<11} scanned={rr.scanned} hits={rr.hits}"
              f" pages={rr.pages} created={rr.created} merged={rr.merged} evidence={rr.evidence}"
              f" normal={rr.normal} unknown={rr.unknown} failed={rr.failed}{flag}"
              + (f" | {rr.note}" if rr.note else ""))
    unsupported = unsupported_count(report)
    print(f"[m3] 汇总: created={report.total('created')} merged={report.total('merged')}"
          f" evidence={report.total('evidence')} unknown={report.total('unknown')}"
          f" failed={report.total('failed')} unsupported={unsupported}")
    if report.backlog is not None:
        flag = " 🔴" if report.backlog.status == "failed" or report.backlog.failed else ""
        print(f"[m3] 证据补偿队列{flag}: {report.backlog.as_summary()}"
              + (f" | {report.backlog.note}" if report.backlog.note else ""))
    # L1a：任一规则/命中失败都非零退出，⛔ 用 exit 0 掩盖部分失败；补偿队列自身故障同罪
    return failed_exit_code(report)


def unsupported_count(report: Report) -> int:
    """未实现来源的规则数：必须显式出现在汇总里，⛔ 不计成功。"""
    return sum(1 for rr in report.rules if rr.status == "unsupported")


def failure_reason(report: Report) -> str:
    """一轮检测失败的稳定原因；空字符串 = 全部成功（含 alias / needs_grant）。

    未实现来源（metric/log/trace 暂无执行器）也算失败：报告里出现 `unsupported`
    时调度不得刷新成功时间，否则会出现"规则一条没跑、任务账显示健康"的假绿。
    """
    rule_failed = sum(1 for rr in report.rules if rr.status == "failed")
    if report.total("failed") or rule_failed:
        return "rule_failed"
    if unsupported_count(report):
        return "unsupported"
    if report.backlog is not None and report.backlog.status == "failed":
        return "backlog_failed"
    return ""


def failed_exit_code(report: Report) -> int:
    return 1 if failure_reason(report) else 0


if __name__ == "__main__":  # pragma: no cover
    from pathlib import Path

    # 直接 `python jobs/ops_detect.py` 时 sys.path 里只有 `jobs/`、没有仓根，`app` 会找不到；这里补上仓根
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    raise SystemExit(main())
