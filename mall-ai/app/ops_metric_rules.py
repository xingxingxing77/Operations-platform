# -*- coding: utf-8 -*-
"""C-P3 指标规则：按快照真实 object_id 计算固定窗口 5xx 率与 p99。"""

from __future__ import annotations

import json
import math
from dataclasses import dataclass
from typing import Mapping, Sequence

from app.ops_rules import Rule
from jobs.ops_metrics_snapshot import snapshot_age_seconds

MAX_SNAPSHOT_AGE_SECONDS = 120
MIN_TRAFFIC_SAMPLES = 20

FIRING = "firing"
CLEAR = "clear"
ZERO_REQUESTS = "zero_requests"
LOW_TRAFFIC = "low_traffic"
UNAVAILABLE = "unavailable"


@dataclass(frozen=True)
class MetricDecision:
    state: str
    reason: str
    row: dict | None = None


def evaluate(rule: Rule, snapshots: Sequence[Mapping], *,
             now=None) -> MetricDecision:
    """按规则中的 window_seconds/threshold 计算；所有缺项都失败关闭。"""
    if rule.incident_type == "DATASOURCE_POOL_EXHAUSTED":
        return _pool(rule, snapshots, now=now)
    if rule.incident_type == "REDIS_MEMORY_HIGH":
        return _redis_memory(rule, snapshots, now=now)
    return _window(rule, snapshots, now=now)


def _window(rule: Rule, snapshots: Sequence[Mapping], *, now) -> MetricDecision:
    if len(snapshots) < 2:
        return MetricDecision(UNAVAILABLE, "need_two_snapshots")
    ordered = sorted(snapshots[:2], key=lambda row: str(row.get("observed_at") or ""))
    older, latest = ordered
    try:
        older_object_id = _object_id(older)
        latest_object_id = _object_id(latest)
    except (TypeError, ValueError):
        return MetricDecision(UNAVAILABLE, "object_identity_missing")
    if older_object_id != latest_object_id:
        return MetricDecision(UNAVAILABLE, "object_identity_mismatch")
    if any(str(row.get("completeness") or "") == "unavailable" or row.get("error_code")
           for row in ordered):
        return MetricDecision(UNAVAILABLE, "snapshot_unavailable")
    older_age = snapshot_age_seconds(older.get("observed_at"), now=now)
    latest_age = snapshot_age_seconds(latest.get("observed_at"), now=now)
    if older_age is None or latest_age is None:
        return MetricDecision(UNAVAILABLE, "snapshot_age_unparseable")
    if older_age > MAX_SNAPSHOT_AGE_SECONDS or latest_age > MAX_SNAPSHOT_AGE_SECONDS:
        return MetricDecision(UNAVAILABLE, "snapshot_stale")
    window_seconds = rule.window_seconds or 120
    if older_age - latest_age < 0 or older_age - latest_age > window_seconds:
        return MetricDecision(UNAVAILABLE, "snapshot_pair_outside_window")

    try:
        metrics_a = _metrics(older)
        metrics_b = _metrics(latest)
        started_a = str(metrics_a.get("process_started_at") or "")
        started_b = str(metrics_b.get("process_started_at") or "")
        if not started_a or started_a != started_b:
            return MetricDecision(UNAVAILABLE, "process_restarted")

        http_a = _http(metrics_a)
        http_b = _http(metrics_b)
        finite_a = _finite_buckets(http_a)
        finite_b = _finite_buckets(http_b)
        total_a, total_b = _integer(http_a, "total"), _integer(http_b, "total")
        hist_a = _integer(http_a, "histogram_window_total")
        hist_b = _integer(http_b, "histogram_window_total")
        samples_a = _integer(http_a, "histogram_samples")
        samples_b = _integer(http_b, "histogram_samples")
        if total_a != hist_a or total_b != hist_b:
            return MetricDecision(UNAVAILABLE, "histogram_total_mismatch")

        total_delta = total_b - total_a
        hist_delta = hist_b - hist_a
        samples_delta = samples_b - samples_a
        if min(total_delta, hist_delta, samples_delta) < 0:
            return MetricDecision(UNAVAILABLE, "counter_delta_negative")
        if samples_delta > hist_delta:
            return MetricDecision(UNAVAILABLE, "histogram_samples_exceed_total")
        boundaries = sorted(set(finite_a) | set(finite_b))
        deltas = {boundary: finite_b.get(boundary, 0) - finite_a.get(boundary, 0)
                  for boundary in boundaries}
        if any(delta < 0 for delta in deltas.values()):
            return MetricDecision(UNAVAILABLE, "histogram_bucket_delta_negative")
    except (TypeError, ValueError, json.JSONDecodeError):
        return MetricDecision(UNAVAILABLE, "snapshot_shape_invalid")

    evidence = {
        "object_id": latest_object_id,
        "from_snapshot_id": older.get("id"),
        "to_snapshot_id": latest.get("id"),
        "from_observed_at": str(older.get("observed_at")),
        "to_observed_at": str(latest.get("observed_at")),
        "window_seconds": older_age - latest_age,
        "process_started_at": started_a,
        "total_delta": total_delta,
        "histogram_window_total_delta": hist_delta,
        "histogram_samples_delta": samples_delta,
        "histogram_bucket_deltas": {str(k): v for k, v in deltas.items()},
    }

    if rule.incident_type == "HTTP_5XX_RATE_HIGH":
        try:
            errors_a = _integer(http_a, "server_errors")
            errors_b = _integer(http_b, "server_errors")
        except (TypeError, ValueError):
            return MetricDecision(UNAVAILABLE, "server_errors_missing")
        errors_delta = errors_b - errors_a
        if errors_delta < 0:
            return MetricDecision(UNAVAILABLE, "server_errors_delta_negative")
        evidence.update({"server_errors_delta": errors_delta})
        if total_delta == 0:
            return MetricDecision(ZERO_REQUESTS, "zero_requests", evidence)
        if total_delta < MIN_TRAFFIC_SAMPLES:
            return MetricDecision(LOW_TRAFFIC, "low_traffic", evidence)
        rate = errors_delta / total_delta
        evidence.update({"server_error_rate": rate,
                         "threshold": rule.threshold})
        state = FIRING if rule.threshold is not None and rate > rule.threshold else CLEAR
        reason = "http_5xx_rate_high" if state == FIRING else "below_threshold"
        return MetricDecision(state, reason, evidence)

    if rule.incident_type == "HTTP_P99_HIGH":
        missing_a = _missing(metrics_a)
        missing_b = _missing(metrics_b)
        if "http.percentile_partial" in missing_a or "http.percentile_partial" in missing_b:
            return MetricDecision(UNAVAILABLE, "histogram_partial")
        if samples_delta == 0:
            return MetricDecision(ZERO_REQUESTS, "zero_requests", evidence)
        if samples_delta < MIN_TRAFFIC_SAMPLES:
            return MetricDecision(LOW_TRAFFIC, "low_traffic", evidence)
        rank = int(math.ceil(0.99 * samples_delta))
        selected = next((boundary for boundary in boundaries if deltas[boundary] >= rank), None)
        if selected is None:
            return MetricDecision(UNAVAILABLE, "p99_bucket_missing")
        evidence.update({"target_rank": rank, "window_p99_ms": selected,
                         "threshold_ms": rule.threshold})
        state = FIRING if rule.threshold is not None and selected > rule.threshold else CLEAR
        reason = "http_p99_high" if state == FIRING else "below_threshold"
        return MetricDecision(state, reason, evidence)

    return MetricDecision(UNAVAILABLE, f"unsupported_metric_rule:{rule.rule_id}")


def _pool(rule: Rule, snapshots: Sequence[Mapping], *, now) -> MetricDecision:
    if not snapshots:
        return MetricDecision(UNAVAILABLE, "snapshot_missing")
    latest = snapshots[0]
    if str(latest.get("completeness") or "") == "unavailable" or latest.get("error_code"):
        return MetricDecision(UNAVAILABLE, "snapshot_unavailable")
    age = snapshot_age_seconds(latest.get("observed_at"), now=now)
    if age is None:
        return MetricDecision(UNAVAILABLE, "snapshot_age_unparseable")
    if age > MAX_SNAPSHOT_AGE_SECONDS:
        return MetricDecision(UNAVAILABLE, "snapshot_stale")
    try:
        metrics = _metrics(latest)
        object_id = _object_id(latest)
        datasource = metrics.get("datasource")
        if not isinstance(datasource, Mapping) or datasource.get("completeness") != "complete":
            return MetricDecision(UNAVAILABLE, "datasource_unavailable")
        active = _number(datasource, "active")
        maximum = _number(datasource, "max")
        waiting = _number(datasource, "waiting")
    except (TypeError, ValueError, json.JSONDecodeError):
        return MetricDecision(UNAVAILABLE, "datasource_shape_invalid")
    if maximum <= 0 or active < 0 or waiting < 0 or active > maximum:
        return MetricDecision(UNAVAILABLE, "datasource_values_invalid")
    utilization = active / maximum
    threshold = rule.threshold if rule.threshold is not None else 0.9
    firing = waiting > 0 or utilization >= threshold
    evidence = {
        "snapshot_id": latest.get("id"),
        "observed_at": str(latest.get("observed_at")),
        "object_id": object_id,
        "kind": datasource.get("kind"),
        "active": active,
        "max": maximum,
        "waiting": waiting,
        "pool_utilization": utilization,
        "threshold": threshold,
    }
    return MetricDecision(FIRING if firing else CLEAR,
                          "connection_pool_exhausted" if firing else "below_threshold",
                          evidence)


def _redis_memory(rule: Rule, snapshots: Sequence[Mapping], *, now) -> MetricDecision:
    if not snapshots:
        return MetricDecision(UNAVAILABLE, "snapshot_missing")
    latest = snapshots[0]
    if str(latest.get("completeness") or "") == "unavailable" or latest.get("error_code"):
        return MetricDecision(UNAVAILABLE, "snapshot_unavailable")
    age = snapshot_age_seconds(latest.get("observed_at"), now=now)
    if age is None:
        return MetricDecision(UNAVAILABLE, "snapshot_age_unparseable")
    if age > MAX_SNAPSHOT_AGE_SECONDS:
        return MetricDecision(UNAVAILABLE, "snapshot_stale")
    try:
        metrics = _metrics(latest)
        object_id = _object_id(latest)
        redis = metrics.get("redis")
        if not isinstance(redis, Mapping) or redis.get("completeness") != "complete":
            return MetricDecision(UNAVAILABLE, "redis_unavailable")
        used = _number(redis, "used_memory")
        maximum = _number(redis, "maxmemory")
    except (TypeError, ValueError, json.JSONDecodeError):
        return MetricDecision(UNAVAILABLE, "redis_shape_invalid")
    if maximum <= 0 or used < 0:
        return MetricDecision(UNAVAILABLE, "redis_values_invalid")
    utilization = used / maximum
    threshold = rule.threshold if rule.threshold is not None else 0.7
    firing = utilization > threshold
    evidence = {
        "snapshot_id": latest.get("id"),
        "observed_at": str(latest.get("observed_at")),
        "object_id": object_id,
        "used_memory": used,
        "maxmemory": maximum,
        "redis_memory_utilization": utilization,
        "threshold": threshold,
    }
    return MetricDecision(FIRING if firing else CLEAR,
                          "redis_memory_high" if firing else "below_threshold",
                          evidence)


def _metrics(snapshot: Mapping) -> dict:
    value = snapshot.get("metrics")
    if isinstance(value, dict):
        return value
    if isinstance(value, (str, bytes, bytearray)):
        decoded = json.loads(value)
        if isinstance(decoded, dict):
            return decoded
    raise TypeError("metrics 不是对象")


def _object_id(snapshot: Mapping) -> str:
    value = str(snapshot.get("object_id") or "").strip()
    if not value:
        raise ValueError("object_id 为空")
    return value


def _missing(metrics: Mapping) -> tuple[str, ...]:
    value = metrics.get("missing") or ()
    return tuple(str(item) for item in value)


def _http(metrics: Mapping) -> Mapping:
    value = metrics.get("http")
    if not isinstance(value, Mapping):
        raise TypeError("http 不是对象")
    return value


def _finite_buckets(http: Mapping) -> dict[float, int]:
    rows = http.get("histogram_buckets")
    if not isinstance(rows, (list, tuple)):
        raise TypeError("histogram_buckets 不是数组")
    out: dict[float, int] = {}
    for row in rows:
        if not isinstance(row, Mapping) or row.get("le_ms") is None:
            continue
        boundary = float(row["le_ms"])
        if not math.isfinite(boundary):
            raise ValueError("有限桶边界不是有限数")
        out[boundary] = out.get(boundary, 0) + _integer(row, "cumulative_count")
    return out


def _integer(values: Mapping, key: str) -> int:
    value = _number(values, key)
    if not float(value).is_integer():
        raise ValueError(f"{key} 不是整数")
    return int(value)


def _number(values: Mapping, key: str) -> float:
    if key not in values or isinstance(values[key], bool):
        raise TypeError(f"缺数值字段 {key}")
    value = float(values[key])
    if not math.isfinite(value):
        raise ValueError(f"{key} 不是有限数")
    return value
