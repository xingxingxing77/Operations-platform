# -*- coding: utf-8 -*-
"""X-P2 只读运维助手判据（mall-ai 侧）。

覆盖：
- 选项回读缺模型配置时 available=false + 固定 reason，不造假模型；
- 上下文脱敏裁剪（凭据/原始提示词响应键剔除、深度/条数/长度上限）；
- 只读工具白名单不含审批/执行/建计划/工作流等写入口；
- 输出解析：JSON/纯文本、未注册动作过滤、超长回复截断标记；
- 注入式 LLM executor 的成功/超时/限流/异常降级；
- HTTP 口内部令牌、参数校验、成功路径、降级路径，以及日志不落提示词/回复原文。
"""

from __future__ import annotations

import asyncio
import json
import logging
from types import SimpleNamespace

import httpx
import pytest

from app import ops_assistant
from conftest import INTERNAL_TOKEN


def _settings(**overrides):
    base = dict(llm_model="test-model", llm_base_url="http://llm.invalid/v1",
                llm_api_key="test-key-1234567890", internal_token=INTERNAL_TOKEN,
                ops_assistant_timeout_seconds=1.0)
    base.update(overrides)
    return SimpleNamespace(**base)


# ---------------------------------------------------------------------------
# 配置与选项
# ---------------------------------------------------------------------------

def test_options_configured_lists_real_model():
    out = ops_assistant.options(_settings(llm_model="deepseek-v4.1-flash"))
    assert out["available"] is True and out["reason"] is None
    assert out["agents"] == [{"id": "sre-readonly", "name": "只读运维助手", "read_only": True}]
    assert out["models"] == [{"id": "deepseek-v4.1-flash", "label": "deepseek-v4.1-flash"}]
    assert out["default_agent"] == "sre-readonly"
    assert out["default_model"] == "deepseek-v4.1-flash"


@pytest.mark.parametrize("missing", ["llm_model", "llm_base_url", "llm_api_key"])
def test_options_unconfigured_reports_reason_and_no_fake_models(missing):
    out = ops_assistant.options(_settings(**{missing: ""}))
    assert out["available"] is False
    assert out["reason"] == "LLM_NOT_CONFIGURED"
    assert out["models"] == []
    assert out["default_model"] is None


# ---------------------------------------------------------------------------
# 上下文脱敏裁剪与工具白名单
# ---------------------------------------------------------------------------

def test_sanitize_context_strips_secrets_and_clamps_shape():
    raw = {
        "plan": {"id": 1, "action": "reconcile_order_payment",
                 "password": "p@ss", "access_token": "tok", "raw_prompt": "hidden"},
        "big": "x" * 900,
        "items": list(range(50)),
        "deep": {"a": {"b": {"c": {"d": {"e": "too deep"}}}}},
    }
    cleaned = ops_assistant.sanitize_context(raw)
    assert "password" not in json.dumps(cleaned)
    assert "access_token" not in json.dumps(cleaned)
    assert "raw_prompt" not in json.dumps(cleaned)
    assert len(cleaned["big"]) == 501 and cleaned["big"].endswith("…")
    assert len(cleaned["items"]) == 20
    assert cleaned["deep"]["a"]["b"]["c"] == "<truncated>"


def test_read_only_tool_whitelist_has_no_write_or_workflow_entries():
    lowered = {name.lower() for name in ops_assistant.READ_ONLY_TOOL_WHITELIST}
    for name in lowered:
        for bad in ("approve", "execute", "reject", "precheck", "dry_run", "dry-run",
                    "workflow", "draft", "repair-plan", "repair_plan", "create", "update",
                    "delete", "write"):
            assert bad not in name, f"{name} 命中写入口关键词 {bad}"
    assert "order_timeline" in ops_assistant.READ_ONLY_TOOL_WHITELIST
    assert "db_readonly:order_snapshot" in ops_assistant.READ_ONLY_TOOL_WHITELIST


def test_build_messages_attaches_sanitized_context_only():
    msgs = ops_assistant.build_messages("为什么计划卡住？", {
        "plan": {"id": 7, "action": "reconcile_order_payment"},
        "token": "should-not-leak",
        "raw_response": "model hidden",
    })
    assert msgs[0]["role"] == "system" and "只读运维助手" in msgs[0]["content"]
    assert msgs[1]["role"] == "user"
    assert "为什么计划卡住？" in msgs[1]["content"]
    assert '"id": 7' in msgs[1]["content"]
    assert "should-not-leak" not in msgs[1]["content"]
    assert "model hidden" not in msgs[1]["content"]


# ---------------------------------------------------------------------------
# 输出解析
# ---------------------------------------------------------------------------

def test_parse_output_json_filters_unregistered_actions():
    raw = json.dumps({
        "reply": "计划仍在审批前预检，请先查看未满足的前置条件。",
        "suggested_steps": [
            {"label": "查看计划详情"}
            , {"label": "发起退款对账", "action": "reconcile_refund_status"},
            {"label": "直接执行计划", "action": "approve_repair_plan"},
            {"label": "", "action": "reconcile_order_payment"},
        ],
    }, ensure_ascii=False)
    out = ops_assistant.parse_output(raw, {"reconcile_refund_status"})
    assert out["reply"].startswith("计划仍在审批前预检")
    assert out["reply_truncated"] is False
    assert [s["label"] for s in out["suggested_steps"]] == ["查看计划详情", "发起退款对账"]
    assert all(s["read_only"] is True for s in out["suggested_steps"])
    assert out["suggested_steps"][0].get("action") is None
    assert out["suggested_steps"][1]["action"] == "reconcile_refund_status"


def test_parse_output_accepts_fenced_json_and_plain_text_fallback():
    fenced = "```json\n{\"reply\": \"建议查看事件详情\", \"suggested_steps\": []}\n```"
    assert ops_assistant.parse_output(fenced, set())["reply"] == "建议查看事件详情"

    plain = ops_assistant.parse_output("这是一段没有 JSON 的纯文本回答", set())
    assert plain["reply"] == "这是一段没有 JSON 的纯文本回答"
    assert plain["suggested_steps"] == []


def test_parse_output_truncates_reply_and_caps_steps():
    raw = json.dumps({
        "reply": "答" * 9000,
        "suggested_steps": [{"label": f"建议{i}"} for i in range(20)],
    }, ensure_ascii=False)
    out = ops_assistant.parse_output(raw, set())
    assert len(out["reply"]) == 8000 and out["reply_truncated"] is True
    assert len(out["suggested_steps"]) == 8


@pytest.mark.parametrize("raw", ["", "   ", None])
def test_parse_output_rejects_empty(raw):
    with pytest.raises(ops_assistant.AssistantUnavailable):
        ops_assistant.parse_output(raw, set())


# ---------------------------------------------------------------------------
# answer() 注入式 executor：成功 / 超时 / 限流 / 上游异常
# ---------------------------------------------------------------------------

def test_answer_calls_executor_and_returns_metadata():
    seen = {}

    async def executor(messages):
        seen["messages"] = messages
        return json.dumps({"reply": "先核对订单支付事实。", "suggested_steps": []})

    out = asyncio.run(ops_assistant.answer(
        "计划为什么不能执行？", {"plan": {"id": 3}}, executor=executor,
        model="test-model", allowed_actions={"reconcile_order_payment"}))
    assert out["reply"] == "先核对订单支付事实。"
    assert out["degraded"] is False and out["error_code"] is None
    assert out["agent"] == "sre-readonly" and out["model"] == "test-model"
    assert seen["messages"][1]["role"] == "user"


def test_answer_timeout_degrades():
    async def slow(messages):
        await asyncio.sleep(0.2)
        return "late"

    with pytest.raises(ops_assistant.AssistantUnavailable) as exc:
        asyncio.run(ops_assistant.answer("q", {}, executor=slow, model="m",
                                         timeout_seconds=0.01))
    assert exc.value.code == "MODEL_TIMEOUT"


def test_answer_executor_429_maps_rate_limited():
    async def limited(messages):
        raise RuntimeError("HTTP 429 rate limit exceeded")

    with pytest.raises(ops_assistant.AssistantRateLimited):
        asyncio.run(ops_assistant.answer("q", {}, executor=limited, model="m"))


def test_answer_executor_error_degrades_without_leaking_text():
    async def broken(messages):
        raise RuntimeError("upstream secret detail")

    with pytest.raises(ops_assistant.AssistantUnavailable) as exc:
        asyncio.run(ops_assistant.answer("q", {}, executor=broken, model="m"))
    assert exc.value.code == "ASSISTANT_UNAVAILABLE"
    assert "secret detail" not in str(exc.value)


# ---------------------------------------------------------------------------
# HTTP 口
# ---------------------------------------------------------------------------

async def _request(app, method, path, *, headers=None, json_body=None):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as client:
        return await client.request(method, path, headers=headers or {}, json=json_body)


def _auth_headers():
    return {"X-Mall-Internal-Token": INTERNAL_TOKEN}


def _app_with(build_app, *, settings=None, executor=None):
    app = build_app()
    if settings is not None:
        app.state.settings = settings
    app.state.ops_assistant_executor = executor
    return app


async def test_options_route_requires_internal_token_and_reports_config(build_app):
    app = _app_with(build_app)
    r = await _request(app, "GET", "/ops/assistant/options")
    assert r.status_code == 401

    r = await _request(app, "GET", "/ops/assistant/options",
                       headers={"X-Mall-Internal-Token": INTERNAL_TOKEN + "-bad"})
    assert r.status_code == 401

    r = await _request(app, "GET", "/ops/assistant/options", headers=_auth_headers())
    assert r.status_code == 200
    data = r.json()["data"]
    assert data["available"] is True
    assert data["default_model"] == "pytest-model"
    assert data["models"] == [{"id": "pytest-model", "label": "pytest-model"}]

    app2 = _app_with(build_app, settings=_settings(llm_api_key=""))
    r2 = await _request(app2, "GET", "/ops/assistant/options", headers=_auth_headers())
    assert r2.status_code == 200
    d2 = r2.json()["data"]
    assert d2["available"] is False and d2["reason"] == "LLM_NOT_CONFIGURED"
    assert d2["models"] == [] and d2["default_model"] is None


async def test_chat_route_requires_internal_token_and_validates_body(build_app):
    async def executor(messages):
        return json.dumps({"reply": "ok", "suggested_steps": []})

    app = _app_with(build_app, executor=executor)
    r = await _request(app, "POST", "/ops/assistant/chat", json_body={"message": "q"})
    assert r.status_code == 401

    r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                       json_body={"message": ""})
    assert r.status_code == 400 and "ASSISTANT_MESSAGE_INVALID" in r.json()["message"]

    r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                       json_body={"message": "q", "context": []})
    assert r.status_code == 400 and "ASSISTANT_CONTEXT_INVALID" in r.json()["message"]

    r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                       json_body={"message": "q", "agent": "other-agent"})
    assert r.status_code == 400 and "ASSISTANT_SELECTION_INVALID" in r.json()["message"]

    r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                       json_body={"message": "q", "model": "unregistered-model"})
    assert r.status_code == 400 and "ASSISTANT_SELECTION_INVALID" in r.json()["message"]


async def test_chat_route_degrades_when_model_not_configured(build_app):
    app = _app_with(build_app, settings=_settings(llm_api_key=""))
    r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                       json_body={"message": "帮我看看计划"})
    assert r.status_code == 503
    data = r.json()["data"]
    assert data["reply"] is None and data["degraded"] is True
    assert data["error_code"] == "ASSISTANT_UNAVAILABLE"
    assert data["suggested_steps"] == []


async def test_chat_route_success_filters_actions_and_hides_raw_content_from_logs(build_app, caplog):
    raw_prompt = "这是用户原始问题-不应进日志"
    model_reply = "这是模型回答-不应进日志"

    async def executor(messages):
        return json.dumps({
            "reply": model_reply,
            "suggested_steps": [
                {"label": "先查订单时间线"},
                {"label": "对账退款", "action": "reconcile_refund_status"},
                {"label": "直接审批执行", "action": "approve_repair_plan"},
            ],
        }, ensure_ascii=False)

    app = _app_with(build_app, executor=executor)
    with caplog.at_level(logging.INFO, logger="mall-ai.routes_ops"):
        r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(), json_body={
            "message": raw_prompt,
            "context": {"plan": {"id": 9, "token": "tok-secret"}},
            "model": "pytest-model",
            "allowed_actions": ["reconcile_refund_status", "reconcile_order_payment"],
        })
    assert r.status_code == 200
    body = r.json()
    data = body["data"]
    assert data["reply"] == model_reply
    assert data["degraded"] is False and data["error_code"] is None
    assert data["agent"] == "sre-readonly" and data["model"] == "pytest-model"
    assert [s["label"] for s in data["suggested_steps"]] == ["先查订单时间线", "对账退款"]
    assert data["suggested_steps"][1]["action"] == "reconcile_refund_status"
    assert raw_prompt not in caplog.text and model_reply not in caplog.text
    assert "tok-secret" not in caplog.text


async def test_chat_route_maps_timeout_rate_limit_and_upstream_failure(build_app, caplog):
    async def slow(messages):
        await asyncio.sleep(0.2)
        return "late"

    app = _app_with(build_app, settings=_settings(ops_assistant_timeout_seconds=0.01), executor=slow)
    r = await _request(app, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                       json_body={"message": "q"})
    assert r.status_code == 503
    assert r.json()["data"]["error_code"] == "ASSISTANT_UNAVAILABLE"
    assert r.json()["data"]["degraded"] is True

    async def limited(messages):
        raise RuntimeError("HTTP 429 too many requests")

    app2 = _app_with(build_app, executor=limited)
    r2 = await _request(app2, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                        json_body={"message": "q"})
    assert r2.status_code == 429
    assert r2.json()["data"]["error_code"] == "ASSISTANT_RATE_LIMITED"
    assert r2.json()["data"]["degraded"] is True

    async def broken(messages):
        raise RuntimeError("boom secret upstream body")

    app3 = _app_with(build_app, executor=broken)
    with caplog.at_level(logging.INFO, logger="mall-ai.routes_ops"):
        r3 = await _request(app3, "POST", "/ops/assistant/chat", headers=_auth_headers(),
                            json_body={"message": "q"})
    assert r3.status_code == 503
    assert r3.json()["data"]["error_code"] == "ASSISTANT_UNAVAILABLE"
    assert "boom secret upstream body" not in r3.text
    assert "boom secret upstream body" not in caplog.text
