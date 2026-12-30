# -*- coding: utf-8 -*-
"""AG-P3 确定性校验节点（`02` §5.2）：证据闸 + strict 假设 + 动作白名单/禁动作 + 未知不得编造。

输入是分析节点产出的 diagnosis（dict）与证据账；输出 `VerificationResult`。
只做确定性判定，不调模型；违规时由调用方回喂一次固定修复提示（`build_repair_instruction`），
仍不过 ⇒ `needs_human=True` 不进 `plan_draft`。
"""

from __future__ import annotations

from typing import Any, Iterable, Mapping

from app import ops_params, ops_scenarios, ops_state

#: 能核验“是否真的取到”的证据种类（与 `ops_diagnosis._KNOWN_EVIDENCE_KINDS` 同族）
_KNOWN_EVIDENCE_KINDS = frozenset({
    "order_snapshot", "order_history", "payment_facts", "active_pay_query", "trade_events",
    "refund_state", "return_apply_state", "order_stock_items", "stock_snapshot",
    "redis_stock_mismatch", "coupon_state", "points_snapshot", "points_history",
    "es_sync_fail_list", "comment_ai_fail_list", "order_timeline", "search_runbook",
})


def _available_evidence_kinds(evidence_log) -> set[str]:
    """证据账里实际取到的证据种类（空结果行不算已取得，同旧规则）。"""
    kinds: set[str] = set()
    rows = evidence_log.rows_by_id() if evidence_log is not None else {}
    for row in rows.values():
        payload = row.get("payload") or {}
        if payload.get("row_count") == 0:
            continue
        source_ref = payload.get("source_ref") or {}
        query_id = source_ref.get("query_id")
        if isinstance(query_id, str) and query_id:
            kinds.add(query_id)
        ref = row.get("reference_id")
        if isinstance(ref, str):
            if ref.startswith("trade-events:"):
                kinds.add("trade_events")
            elif ref.startswith("order:"):
                kinds.add("order_timeline")
            elif ref in _KNOWN_EVIDENCE_KINDS:
                kinds.add(ref)
    return kinds


def build_repair_instruction(errors: list[dict]) -> str:
    """固定修复提示：只回喂违规 code 与证据缺口，不是自由反思。"""
    lines = [f"- [{e.get('code')}] {e.get('hypothesis') or e.get('action') or ''} {e.get('detail') or ''}".strip()
             for e in errors]
    return ("上一份结论未通过确定性校验，请只修正下列违规并**重新输出完整诊断 JSON**，"
            "不要解释：\n" + "\n".join(lines))


def verify_diagnosis(diagnosis: Mapping[str, Any], *, evidence_log, scenario_id: str | None = None,
                     allowed_actions: Iterable[str] = (), action_params: Mapping[str, Any] | None = None,
                     registry=None, extra_forbidden: Iterable[str] = (),
                     needs_human: bool = False, require_params: bool = True) -> ops_state.VerificationResult:
    """对分析师产出的 diagnosis 做确定性校验；返回 `VerificationResult`。"""
    errors: list[dict] = []
    rows = evidence_log.rows_by_id() if evidence_log is not None else {}
    index = evidence_log.index() if evidence_log is not None else {}
    hypotheses = list(diagnosis.get("hypotheses") or [])

    # 1/2. 证据闸：supported 要 ≥1 支持证据、refuted 要 ≥1 反证；引用 id 必须存在
    for h in hypotheses:
        hid = str(h.get("id"))
        state = str(h.get("state"))
        support = list(h.get("supporting_evidence_ids") or [])
        contra = list(h.get("contradicting_evidence_ids") or [])
        if state == "supported" and not support:
            errors.append({"code": "evidence_missing", "hypothesis": hid,
                           "detail": "supported 必须带 supporting_evidence_ids"})
        if state == "refuted" and not contra:
            errors.append({"code": "evidence_missing", "hypothesis": hid,
                           "detail": "refuted 必须带 contradicting_evidence_ids"})
        for eid in support + contra:
            if eid not in rows or eid not in index:
                errors.append({"code": "evidence_unknown", "hypothesis": hid,
                               "detail": f"证据 id 不存在：{eid}"})
            elif int(rows[eid].get("incident_id") or 0) not in (0, _incident_of(evidence_log)):
                errors.append({"code": "evidence_cross_incident", "hypothesis": hid,
                               "detail": f"证据 id {eid} 跨 incident"})

    # 3. strict 假设必需证据种类未取得 ⇒ 不能 supported
    spec = ops_scenarios.get_scenario(str(scenario_id or "")) if scenario_id else None
    strict = set(spec.strict_hypotheses) if spec is not None else set()
    if strict:
        available = _available_evidence_kinds(evidence_log)
        for h in hypotheses:
            hid = str(h.get("id"))
            if str(h.get("state")) != "supported" or hid not in strict:
                continue
            hspec = ops_scenarios.HYPOTHESIS_BY_ID.get(hid)
            if hspec is None:
                continue
            missing = [k for k in hspec.required_evidence
                       if k in _KNOWN_EVIDENCE_KINDS and k not in available]
            if missing:
                errors.append({"code": "strict_required_missing", "hypothesis": hid,
                               "detail": "缺必需证据：" + ",".join(missing)})

    # 4. 推荐动作：场景正白名单 ∩ 全局可起草，且不在禁动作；参数合契约
    action = diagnosis.get("recommended_action")
    allowed = set(allowed_actions or ())
    if spec is not None and allowed:
        allowed = allowed & set(spec.planner_action_refs)
    forbidden = set(spec.forbidden_action_refs) if spec is not None else set()
    forbidden |= {str(x) for x in extra_forbidden if x}
    if action is not None:
        if action in forbidden:
            errors.append({"code": "action_forbidden", "action": action,
                           "detail": "动作在场景/单案禁动作内"})
        elif allowed and action not in allowed:
            errors.append({"code": "action_not_allowed", "action": action,
                           "detail": "动作不在本场景正白名单"})
        if require_params and (not errors or not any(
                e["code"] in ("action_forbidden", "action_not_allowed") for e in errors)):
            param_errors = ops_params.validate_action_params(action, diagnosis.get("recommended_params") or {})
            for msg in param_errors:
                errors.append({"code": "param_invalid", "action": action, "detail": msg})

    # 5. 未知/需人工：任何无证据的 supported 都算编造根因
    if needs_human or (spec is None):
        for h in hypotheses:
            if str(h.get("state")) == "supported" and not list(h.get("supporting_evidence_ids") or []):
                errors.append({"code": "unknown_claimed_root_cause", "hypothesis": str(h.get("id")),
                               "detail": "未知场景不得给出无证据的 supported 断言"})

    passed = not errors
    return ops_state.VerificationResult(passed=passed, errors=errors,
                                        repaired=False, needs_human=not passed)


def _incident_of(evidence_log) -> int:
    return int(getattr(evidence_log, "incident_id", 0) or 0)
