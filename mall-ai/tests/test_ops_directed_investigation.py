# -*- coding: utf-8 -*-
"""Q-P3 定向调查：只跑指定业务域调查员，不触发整套诊断、不产计划草稿。"""

from __future__ import annotations

import asyncio
import json

from app.agents import ops_diagnosis
from jobs import ops_diagnose


class _FakeRuntime:
    def __init__(self):
        self.tools_calls: list[str] = []
        self.incident = {
            "id": 7,
            "incident_no": "INC-DIRECTED-1",
            "order_id": 88321,
            "type": "PAY_ORDER_MISMATCH",
            "title": "支付成功但订单仍处于待支付",
        }

    def load_incident(self, run_id: int):
        return dict(self.incident)

    def tools_for(self, domain: str, *, evidence_sink=None, incident=None):
        self.tools_calls.append(domain)
        return {}


def _evidence_log():
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    log.hydrate([{
        "id": 1001, "domain": "A", "source_type": 1,
        "reference_id": "oms_order:88321", "payload": {"summary": "订单待支付"},
    }])
    return log


def _final_result(domain: str = "A") -> str:
    return json.dumps({
        "domain": domain,
        "findings": [{"statement": "订单仍为待支付", "evidence_ids": [1001],
                      "confidence_note": "订单快照"}],
        "unresolved": ["缺消费者日志"],
        "missing_evidence": ["mq_consumer_log"],
    }, ensure_ascii=False)


def test_directed_marker_recognizes_only_directed_investigation():
    assert ops_diagnose._directed_marker(
        {"diagnosis": {"kind": "directed_investigation", "domain": "A"}}) == {
        "kind": "directed_investigation", "domain": "A"}
    assert ops_diagnose._directed_marker(
        {"diagnosis": json.dumps({"kind": "directed_investigation", "domain": "B"})})["domain"] == "B"
    assert ops_diagnose._directed_marker({"diagnosis": None}) is None
    assert ops_diagnose._directed_marker({"diagnosis": {"kind": "other"}}) is None
    assert ops_diagnose._directed_marker({}) is None


def test_directed_investigation_runs_only_requested_domain_and_skips_plan_draft():
    runtime = _FakeRuntime()
    incidents: list[int] = []

    async def executor(messages):
        return _final_result("A")

    finished: list[tuple[int, dict]] = []

    def finish(status: int, snapshot: dict):
        finished.append((status, snapshot))
        return {"result_code": "FINISHED", "actual_status": status}

    events: list[dict] = []
    result = asyncio.run(ops_diagnose._run_directed_investigation(
        {"kind": "directed_investigation", "domain": "A"},
        run={"incident_id": 7}, run_id=12, runtime=runtime, executor=executor,
        log=_evidence_log(), writer=events, finish=finish, model_version="test-model",
        cancel_check=lambda: False, lease_lost=asyncio.Event()))

    assert result["result"] == "DONE"
    assert result["domain"] == "A" and result["findings"] == 1
    assert runtime.tools_calls == ["A"]          # 只给指定域装工具，不触发整套诊断
    assert len(finished) == 1
    status, snapshot = finished[0]
    assert status == 3
    assert snapshot["diagnosis"]["kind"] == "directed_investigation"
    assert snapshot["diagnosis"]["domain"] == "A"
    assert snapshot["diagnosis"]["findings"][0]["statement"] == "订单仍为待支付"
    assert snapshot["plan_generation_status"] == "SKIPPED"
    assert snapshot["plan_generation_reason"] == "DIRECTED_INVESTIGATION"
    assert snapshot["missing_evidence"] == ["mq_consumer_log"]
    assert snapshot["agents"][0]["agent_id"] == "A"
    assert any(event.get("event") == "agent.started" for event in events)
    assert any(event.get("event") == "agent.completed" for event in events)


def test_directed_investigation_invalid_domain_fails_without_tools():
    runtime = _FakeRuntime()
    finished: list[tuple[int, dict]] = []

    def finish(status: int, snapshot: dict):
        finished.append((status, snapshot))
        return {"result_code": "FINISHED", "actual_status": status}

    async def executor(messages):
        raise AssertionError("invalid domain must not call the model")

    result = asyncio.run(ops_diagnose._run_directed_investigation(
        {"kind": "directed_investigation", "domain": "Z"},
        run={"incident_id": 7}, run_id=13, runtime=runtime, executor=executor,
        log=_evidence_log(), writer=[], finish=finish, model_version="test-model",
        cancel_check=lambda: False, lease_lost=asyncio.Event()))

    assert result["result"] == "FAILED"
    assert runtime.tools_calls == []
    assert finished[0][0] == 4
    assert finished[0][1]["diagnosis"]["error"] == "invalid-domain:Z"
