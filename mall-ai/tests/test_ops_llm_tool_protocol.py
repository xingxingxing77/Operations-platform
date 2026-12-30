# -*- coding: utf-8 -*-
"""AG-P3 工具协议适配判据（B 段）：JSON 契约默认路径与 Native 工具调用转换。"""

from __future__ import annotations

import pytest

from app.agents import ops_task_loop


def test_json_adapter_parses_tool_requests_with_fence_and_concatenated_objects():
    raw = '```json\n{"tool_requests":[{"tool":"db_readonly:order_snapshot","params":{"order_id":11}}]}\n```'
    turn = ops_task_loop.JsonContractAdapter().parse(raw)
    assert turn.final is None
    assert [(c.name, c.params) for c in turn.tool_calls] == [
        ("db_readonly:order_snapshot", {"order_id": 11})]
    # 裸 tool 对象（被标点粘开）也能认出
    raw2 = '{"tool":"db_readonly:order_history","params":{"order_id":11,"limit":10}}'
    turn2 = ops_task_loop.JsonContractAdapter().parse(raw2)
    assert turn2.tool_calls[0].name == "db_readonly:order_history"


def test_json_adapter_parses_final_result_shape():
    raw = ('{"type":"result","task_id":"t1","findings":[{"statement":"订单待支付",'
           '"evidence_ids":[1],"confidence_note":""}],"unresolved":[],"missing_evidence":[]}')
    turn = ops_task_loop.JsonContractAdapter().parse(raw)
    assert turn.final is not None
    assert turn.final["findings"][0]["evidence_ids"] == [1] and turn.tool_calls == []
    # 旧形状（domain 终稿）继续可解析
    raw2 = ('{"domain":"A","findings":[{"statement":"x","evidence_ids":[1],"confidence_note":""}],'
            '"unresolved":[],"missing_evidence":[]}')
    assert ops_task_loop.JsonContractAdapter().parse(raw2).final is not None


def test_json_adapter_garbage_returns_empty_turn():
    turn = ops_task_loop.JsonContractAdapter().parse("今天天气不错，没有 JSON")
    assert turn.final is None and turn.tool_calls == []


def test_native_adapter_converts_openai_tools_and_response():
    adapter = ops_task_loop.NativeToolAdapter()
    schemas = {"db_readonly:order_snapshot": {
        "type": "object", "properties": {"order_id": {"type": "integer"}},
        "required": ["order_id"], "additionalProperties": False}}
    tools = adapter.to_openai_tools(schemas)
    assert tools[0]["type"] == "function"
    assert tools[0]["function"]["name"] == "db_readonly:order_snapshot"
    msg = {"role": "assistant", "content": None, "tool_calls": [{
        "id": "c1", "type": "function",
        "function": {"name": "db_readonly:order_snapshot", "arguments": '{"order_id": 11}'}}]}
    turn = adapter.from_openai_message(msg)
    assert turn.final is None
    assert [(c.name, c.params) for c in turn.tool_calls] == [
        ("db_readonly:order_snapshot", {"order_id": 11})]
    final_msg = {"role": "assistant", "content": '{"type":"result","findings":[],"unresolved":[],"missing_evidence":[]}'}
    turn2 = adapter.from_openai_message(final_msg)
    assert turn2.final is not None and turn2.tool_calls == []


def test_select_adapter_by_protocol_config():
    assert isinstance(ops_task_loop.select_adapter("json"), ops_task_loop.JsonContractAdapter)
    assert isinstance(ops_task_loop.select_adapter("native"), ops_task_loop.NativeToolAdapter)
    with pytest.raises(ValueError):
        ops_task_loop.select_adapter("grpc")


def test_project_observation_truncates_rows_and_chars():
    rows = [{"id": i, "note": "x" * 50} for i in range(30)]
    env = {"ok": True, "data": rows, "evidence_id": 7, "tool": "t"}
    obs = ops_task_loop.project_observation(env, max_rows=20, max_chars=4000)
    assert len(obs["data"]) == 20 and obs["truncated"] is True
    assert obs["evidence_id"] == 7
    obs2 = ops_task_loop.project_observation(
        {"ok": True, "data": {"note": "x" * 5000}, "tool": "t"}, max_chars=500)
    assert obs2["truncated"] is True and len(str(obs2["data"])) < 1000
