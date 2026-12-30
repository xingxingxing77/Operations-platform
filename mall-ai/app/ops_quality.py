# -*- coding: utf-8 -*-
"""C-P0 检测质量账本 v0：把 `ops_incident` 聚成"每条规则干得怎么样"的只读账。

口径在下面写死，测试逐条钉住：

- **规则归属** = `fingerprint` 第一个冒号前的前缀（`{rule_id}:{对象主键}:{对象表}`）；不在规则注册表里的
  前缀单列 `unknown`，⛔ 不丢、不并进总数了事。
- **事件数 events** = 行数；**原始检出 detections** = `SUM(detect_count)`（空/0 按 1 计，防旧行漏算）。
- **归并次数 merged** = `detections - events`（同一事件被重复检出几次）。
- **误报** = `status=7`；**已解决** = `4`；**已关闭** = `6`；**活动** = `1/2/3/5`。
- **确认率** = `(已解决 + 已关闭) / (已解决 + 已关闭 + 误报)`；分母 0 记 `None`，⛔ 不写 0 冒充。
- **MTTR** = `status` 为 4/6 且 `detected_at`/`resolved_at` 都非空时的分钟数均值（先累加秒再取整，
  避免逐条四舍五入放偏差）；样本 0 记 `None`。

本模块只做纯聚合，不连库。SQL 与连接在 `jobs/ops_quality_ledger.py`，且只走 `ops_reader`。
"""

from __future__ import annotations

import datetime as dt
import unicodedata
from dataclasses import dataclass, field
from typing import Any, Collection, Iterable, Mapping

#: `ops_incident.status` 的七个取值（见 `document/sql/upgrade-ops-tables.sql:29`）
STATUS_OPEN = 1
STATUS_IN_PROGRESS = 2
STATUS_WAITING_REPAIR = 3
STATUS_RESOLVED = 4
STATUS_ESCALATED = 5
STATUS_CLOSED = 6
STATUS_FALSE_POSITIVE = 7

#: 活动集：与 `ops_rules.ACTIVE_STATUSES` 同一口径（升级中的问题仍占坑）
ACTIVE_STATUSES = (STATUS_OPEN, STATUS_IN_PROGRESS, STATUS_WAITING_REPAIR, STATUS_ESCALATED)
#: 计入"确认"的终态：已解决 + 已关闭
CONFIRMED_STATUSES = (STATUS_RESOLVED, STATUS_CLOSED)

#: 指纹缺失/前缀为空时的归类；`(全部)` 是汇总行，不是规则
UNKNOWN_RULE_ID = "(unknown)"
TOTAL_RULE_ID = "(全部)"


@dataclass(frozen=True)
class RuleQuality:
    """一条规则（或汇总行）的质量读数；比率/耗时无样本时为 `None`。"""

    rule_id: str
    events: int = 0
    detections: int = 0
    merged: int = 0
    false_positives: int = 0
    resolved: int = 0
    closed: int = 0
    active: int = 0
    other: int = 0
    confirm_rate: float | None = None
    mttr_minutes: int | None = None
    mttr_samples: int = 0
    #: AG-P2 · 09 §4.1：检测作业上报的 unknown 次数（按 rule_id；无上报记 0）
    unknown_count: int = 0
    #: AG-P2 · 09 §4.1：ops_audit_event 中 FALSE_POSITIVE 按 reason_code 分组计数（只读聚合）
    false_positive_by_reason: dict[str, int] = field(default_factory=dict)


@dataclass(frozen=True)
class QualityLedger:
    """一次账本结果：已知规则逐条（含零命中）+ 未知前缀 + 汇总。"""

    rules: tuple[RuleQuality, ...]
    unknown: tuple[RuleQuality, ...]
    total: RuleQuality


class _Acc:
    """可变的累加器；只在 `build_ledger` 内部用。"""

    __slots__ = ("events", "detections", "false_positives", "resolved", "closed",
                 "active", "other", "mttr_seconds", "mttr_samples")

    def __init__(self) -> None:
        self.events = 0
        self.detections = 0
        self.false_positives = 0
        self.resolved = 0
        self.closed = 0
        self.active = 0
        self.other = 0
        self.mttr_seconds = 0.0
        self.mttr_samples = 0


def rule_id_of(fingerprint: Any) -> str:
    """指纹 → 规则编号；空指纹/空前缀归到 `(unknown)`，⛔ 不当成"没有这条记录"。"""
    text = str(fingerprint or "").strip()
    if not text:
        return UNKNOWN_RULE_ID
    prefix = text.split(":", 1)[0].strip()
    return prefix or UNKNOWN_RULE_ID


def _status_of(value: Any) -> int | None:
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def _detect_count_of(value: Any) -> int:
    """旧行可能为 NULL/0；按"至少被检出一次"计，否则 `merged` 会算出负数。"""
    try:
        count = int(value)
    except (TypeError, ValueError):
        return 1
    return max(1, count)


def _add(acc: _Acc, row: Mapping[str, Any]) -> None:
    acc.events += 1
    acc.detections += _detect_count_of(row.get("detect_count"))

    status = _status_of(row.get("status"))
    if status == STATUS_FALSE_POSITIVE:
        acc.false_positives += 1
    elif status == STATUS_RESOLVED:
        acc.resolved += 1
    elif status == STATUS_CLOSED:
        acc.closed += 1
    elif status in ACTIVE_STATUSES:
        acc.active += 1
    else:
        acc.other += 1

    if status in CONFIRMED_STATUSES:
        detected_at = row.get("detected_at")
        resolved_at = row.get("resolved_at")
        if isinstance(detected_at, dt.datetime) and isinstance(resolved_at, dt.datetime):
            seconds = (resolved_at - detected_at).total_seconds()
            if seconds >= 0:
                acc.mttr_seconds += seconds
                acc.mttr_samples += 1


def _finalize(rule_id: str, acc: _Acc, *, unknown_count: int = 0,
              fp_by_reason: Mapping[str, int] | None = None) -> RuleQuality:
    denominator = acc.resolved + acc.closed + acc.false_positives
    confirm_rate = (acc.resolved + acc.closed) / denominator if denominator else None
    mttr_minutes = (int(round(acc.mttr_seconds / acc.mttr_samples / 60))
                    if acc.mttr_samples else None)
    return RuleQuality(
        rule_id=rule_id,
        events=acc.events,
        detections=acc.detections,
        merged=acc.detections - acc.events,
        false_positives=acc.false_positives,
        resolved=acc.resolved,
        closed=acc.closed,
        active=acc.active,
        other=acc.other,
        confirm_rate=confirm_rate,
        mttr_minutes=mttr_minutes,
        mttr_samples=acc.mttr_samples,
        unknown_count=int(unknown_count or 0),
        false_positive_by_reason=dict(fp_by_reason or {}),
    )


def _merge_counts(target: dict[str, int], source: Mapping[str, int] | None) -> None:
    for reason, count in (source or {}).items():
        target[reason] = target.get(reason, 0) + int(count or 0)


def build_ledger(rows: Iterable[Mapping[str, Any]], *,
                 known_rule_ids: Collection[str],
                 unknown_counts: Mapping[str, int] | None = None,
                 false_positive_reasons: Mapping[str, Mapping[str, int]] | None = None) -> QualityLedger:
    """按规则聚合；已知规则即使零命中也会出现一行（否则"这条规则从没跑过"看不出来）。

    AG-P2（09 §4.1）：`unknown_counts` 为检测作业按规则上报的 unknown 次数；
    `false_positive_reasons` 为 ops_audit_event 中 FALSE_POSITIVE 按 rule_id → reason_code 的
    分组计数。两者均可选、缺省不改变旧字段与确认率公式；total 行按规则前缀累加。
    """
    known = sorted(set(known_rule_ids))
    known_accs: dict[str, _Acc] = {rule_id: _Acc() for rule_id in known}
    unknown_accs: dict[str, _Acc] = {}
    total = _Acc()

    for row in rows:
        rule_id = rule_id_of(row.get("fingerprint"))
        bucket = known_accs.get(rule_id)
        if bucket is None:
            bucket = unknown_accs.setdefault(rule_id, _Acc())
        _add(bucket, row)
        _add(total, row)

    unknown_counts = dict(unknown_counts or {})
    fp_reasons = dict(false_positive_reasons or {})
    for rule_id in fp_reasons:
        if rule_id not in known_accs and rule_id not in unknown_accs:
            unknown_accs[rule_id] = _Acc()
    for rule_id in unknown_counts:
        if rule_id not in known_accs and rule_id not in unknown_accs:
            unknown_accs[rule_id] = _Acc()

    total_unknown = sum(int(v or 0) for v in unknown_counts.values())
    total_fp: dict[str, int] = {}
    for reason_map in fp_reasons.values():
        _merge_counts(total_fp, reason_map)

    def _row(rule_id: str, acc: _Acc) -> RuleQuality:
        return _finalize(rule_id, acc,
                         unknown_count=unknown_counts.get(rule_id, 0),
                         fp_by_reason=fp_reasons.get(rule_id) or {})

    return QualityLedger(
        rules=tuple(_row(rule_id, known_accs[rule_id]) for rule_id in known),
        unknown=tuple(_row(rule_id, unknown_accs[rule_id]) for rule_id in sorted(unknown_accs)),
        total=_finalize(TOTAL_RULE_ID, total, unknown_count=total_unknown,
                        fp_by_reason=total_fp),
    )


# ---------------------------------------------------------------------------
# 输出：JSON / 表格（表格按东亚字符宽度对齐，避免中文把列顶歪）
# ---------------------------------------------------------------------------

_HEADERS = ("规则", "事件", "检出", "归并", "误报", "已解决", "已关闭", "活动", "其它",
            "确认率", "MTTR(分钟)")


def _rate_text(rate: float | None) -> str:
    return "-" if rate is None else f"{rate * 100:.1f}%"


def _mttr_text(minutes: int | None) -> str:
    return "-" if minutes is None else str(minutes)


def _row_text(item: RuleQuality) -> tuple[str, ...]:
    return (item.rule_id, str(item.events), str(item.detections), str(item.merged),
            str(item.false_positives), str(item.resolved), str(item.closed),
            str(item.active), str(item.other), _rate_text(item.confirm_rate),
            _mttr_text(item.mttr_minutes))


def _display_width(text: str) -> int:
    return sum(2 if unicodedata.east_asian_width(ch) in ("W", "F") else 1 for ch in text)


def _pad(text: str, width: int) -> str:
    return text + " " * max(0, width - _display_width(text))


def render_table(ledger: QualityLedger) -> str:
    """固定宽度表格；未知前缀与汇总行都带上，避免"总数对不上但没人发现"。"""
    rows = [_HEADERS]
    rows.extend(_row_text(item) for item in ledger.rules)
    rows.extend(_row_text(item) for item in ledger.unknown)
    rows.append(_row_text(ledger.total))
    widths = [max(_display_width(row[i]) for row in rows) for i in range(len(_HEADERS))]
    return "\n".join("  ".join(_pad(cell, widths[i]) for i, cell in enumerate(row)).rstrip()
                     for row in rows)


def ledger_as_dict(ledger: QualityLedger) -> dict:
    def item_as_dict(item: RuleQuality) -> dict:
        return {
            "rule_id": item.rule_id,
            "events": item.events,
            "detections": item.detections,
            "merged": item.merged,
            "false_positives": item.false_positives,
            "resolved": item.resolved,
            "closed": item.closed,
            "active": item.active,
            "other": item.other,
            "confirm_rate": item.confirm_rate,
            "mttr_minutes": item.mttr_minutes,
            "mttr_samples": item.mttr_samples,
            "unknown_count": item.unknown_count,
            "false_positive_by_reason": dict(item.false_positive_by_reason),
        }

    return {
        "rules": [item_as_dict(item) for item in ledger.rules],
        "unknown": [item_as_dict(item) for item in ledger.unknown],
        "total": item_as_dict(ledger.total),
    }
