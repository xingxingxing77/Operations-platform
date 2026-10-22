# -*- coding: utf-8 -*-
"""MallOps 检测作业（手动单次 CLI：`python -m jobs.ops_detect [--rule A1] [--dry-run]`）。

一跑做三件事：扫库（`ops_reader` 白名单 SQL）→ A1 规则走主动查单三分流（判定语义与 Java 侧
`AlipayServiceImpl.query` 一致：TRADE_SUCCESS + 金额相符才算真实异常）→ 建/归并 incident
并附首批证据（`ops_writer`）。

约束：v1 只做手动单次，不布定时调度。查单失败/通道不可用记为扫描失败，不建事件（fail-closed）。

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
import sys
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation

import httpx

from app import db_ops, ops_rules
from app.ops_rules import RULES, RULES_BY_ID, Rule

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
    status: str = "ok"      # ok / alias / needs_grant / failed
    scanned: int = 0
    hits: int = 0
    created: int = 0
    merged: int = 0
    normal: int = 0
    unknown: int = 0
    failed: int = 0
    note: str = ""


@dataclass
class Report:
    rules: list[RuleReport] = field(default_factory=list)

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
    return 1, f"{rule.object_name}:{key}", {"rule": rule.rule_id, "row": row}


def _process_hit(rule: Rule, row: dict, portal_query, writer,
                 rr: RuleReport, dry_run: bool) -> None:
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
             {"trade_status": fact.trade_status, "amount": fact.amount,
              "channel": fact.channel, "queried_at": fact.queried_at}),
        ]
    else:
        incident_type, severity = rule.incident_type, rule.severity
        title = _title(rule, row)
        evidences = [_evidence_snapshot_row(rule, row)]

    if dry_run:
        rr.note = "dry-run（未落库）"
        return
    incident_id, created = db_ops.upsert_incident(
        writer, fingerprint=fp, incident_type=incident_type, severity=severity, title=title,
        order_id=int(row["id"]) if rule.object_name == "oms_order" else
        (int(row["order_id"]) if "order_id" in row else None),
        order_sn=row.get("order_sn"))
    if created:
        rr.created += 1
        # 首批证据只在事件新建时写入；归并分支拿不到事件 id（ops_writer 对 ops_incident 没有 SELECT 权限）
        for source_type, reference_id, payload in evidences:
            db_ops.append_evidence(writer, incident_id=incident_id, source_type=source_type,
                                   reference_id=reference_id, payload=payload)
    else:
        rr.merged += 1


def run_detection(reader, writer, portal_query, *, stock_anomalies=None,
                  seckill_mismatches=None,
                  rule_ids: list[str] | None = None, params: dict | None = None,
                  dry_run: bool = False) -> Report:
    """扫一轮库。回调约定：`portal_query(order_id, order_sn) -> QueryFact` 主动查单；
    `stock_anomalies() -> list[dict]` 与 `seckill_mismatches() -> list[dict]` 分别是 C1/C2 规则的
    HTTP 取数器，未传入时对应规则记为 failed。"""
    if rule_ids:
        unknown_ids = set(rule_ids) - set(RULES_BY_ID)
        if unknown_ids:
            raise ValueError(f"未知规则：{sorted(unknown_ids)}（注册表只有 {sorted(RULES_BY_ID)}）")
    selected = [r for r in RULES if rule_ids is None or r.rule_id in rule_ids]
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
        try:
            if rule.source == "http":
                fetcher = {"C1": stock_anomalies, "C2": seckill_mismatches}.get(rule.rule_id)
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
    return report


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
# CLI 入口（手动单次，无定时调度）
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

    settings = load_settings()
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    params = {
        "grace": settings.ops_detect_grace_minutes,
        "timeout": settings.ops_detect_timeout_minutes,
        "overdue_days": settings.ops_detect_return_overdue_days,
        "unknown_hours": settings.ops_detect_refund_unknown_hours,
        "threshold": settings.ops_detect_low_stock_threshold,
        "batch": args.limit or settings.ops_detect_batch,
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

            def seckill_mismatches() -> list[dict]:
                if not settings.admin_base_url:
                    raise RuntimeError("未配 mall.ai.admin.base-url ⇒ C2 取数器缺席")
                return http_seckill_mismatches(http, settings.admin_base_url, settings.internal_token)

            report = run_detection(reader, writer, portal_query,
                                   stock_anomalies=stock_anomalies,
                                   seckill_mismatches=seckill_mismatches,
                                   rule_ids=args.rule, params=params, dry_run=args.dry_run)
    finally:
        reader.close()
        writer.close()

    print(f"[m3] 检测完成（dry-run={args.dry_run}）")
    for rr in report.rules:
        flag = "" if rr.status == "ok" or rr.status in ("alias", "needs_grant") else f" 🔴{rr.status}"
        print(f"[m3] {rr.rule_id:<3} {rr.status:<11} scanned={rr.scanned} hits={rr.hits}"
              f" created={rr.created} merged={rr.merged} normal={rr.normal}"
              f" unknown={rr.unknown} failed={rr.failed}{flag}"
              + (f" | {rr.note}" if rr.note else ""))
    print(f"[m3] 汇总: created={report.total('created')} merged={report.total('merged')}"
          f" unknown={report.total('unknown')} failed={report.total('failed')}")
    return 0


if __name__ == "__main__":  # pragma: no cover
    from pathlib import Path

    # 直接 `python jobs/ops_detect.py` 时 sys.path 里只有 `jobs/`、没有仓根，`app` 会找不到；这里补上仓根
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    raise SystemExit(main())
