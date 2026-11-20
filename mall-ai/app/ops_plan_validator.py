# -*- coding: utf-8 -*-
"""诊断计划的确定性校验（P2-2）。

落库前最后一道硬闸，与模型无关：
1) 动作必须在本场景正白名单内；
2) 参数按动作注册表契约校验（与人工建计划共用 `ops_params`）；
3) 必须存在 supported 假设，且其引用的证据都在本次运行证据账本里；
4) 证据必须新鲜（默认 15 分钟；缺时刻的老数据/测试桩不判过期）。
"""

from __future__ import annotations

import datetime as _dt
from typing import Any, Mapping

from app import ops_params

#: 计划定稿时允许的证据最大年龄；一次 run 的期限是分钟级，15 分钟足以覆盖
DEFAULT_MAX_EVIDENCE_AGE_SECONDS = 900


def _parse_time(value: Any) -> _dt.datetime | None:
    if isinstance(value, _dt.datetime):
        parsed = value
    elif isinstance(value, str) and value.strip():
        text = value.strip().replace("Z", "+00:00")
        try:
            parsed = _dt.datetime.fromisoformat(text)
        except ValueError:
            return None
    else:
        return None
    if parsed.tzinfo is not None:
        parsed = parsed.astimezone().replace(tzinfo=None)
    return parsed


def validate_plan_draft(*, action: str, params: Mapping[str, Any] | None,
                        allowed_actions: Any, diagnosis: Mapping[str, Any],
                        evidence_log, max_evidence_age_seconds: int = DEFAULT_MAX_EVIDENCE_AGE_SECONDS,
                        now: _dt.datetime | None = None) -> list[str]:
    """返回拒绝原因列表（空 = 通过）；调用方只需看第一条即可给出可读 note。"""
    errors: list[str] = []
    if action not in allowed_actions:
        errors.append(f"action_not_allowed:{action}")
    errors.extend(ops_params.validate_action_params(action, params))

    supported = [h for h in (diagnosis.get("hypotheses") or [])
                 if str(h.get("state")) == "supported"]
    if not supported:
        errors.append("no_supported_hypothesis")
    cited = sorted({int(eid) for h in supported
                    for eid in (h.get("supporting_evidence_ids") or [])})
    rows = evidence_log.rows_by_id()
    missing = [eid for eid in cited if eid not in rows]
    if missing:
        errors.append("missing_evidence:" + ",".join(str(eid) for eid in missing))

    current = now or _dt.datetime.now()
    stale = []
    for eid in cited:
        observed = _parse_time((rows.get(eid) or {}).get("observed_at"))
        if observed is not None and (current - observed).total_seconds() > max_evidence_age_seconds:
            stale.append(eid)
    if stale:
        errors.append("stale_evidence:" + ",".join(str(eid) for eid in stale))
    return errors
