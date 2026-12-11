# -*- coding: utf-8 -*-
"""OpenCode Go 通道的会话头判据。

2026-12-11 用户令切到 OpenCode Go (Chat)：网关要求每个请求带 `x-opencode-session`，
缺了直接 400 MissingSessionID。本文件钉三件事：
- opencode.ai 目标自动带一个 `mall-ai-` 前缀的会话号；
- 其它通道不乱加头（StepFun/ARK 等存量行为不变）；
- 显式 `MALL_AI_LLM_SESSION_ID` 优先（便于复现同一路由）。
"""

from __future__ import annotations

from app.config import Settings
from app.llm import LlmStream


def _settings(base_url: str) -> Settings:
    return Settings(llm_base_url=base_url, llm_model="deepseek-v4.1-flash",
                    llm_api_key="not-a-real-key", internal_token="t",
                    portal_base_url="http://example.invalid")


def _headers(llm: LlmStream) -> dict:
    return dict(llm._client.default_headers)


def test_opencode_target_gets_generated_session(monkeypatch):
    monkeypatch.delenv("MALL_AI_LLM_SESSION_ID", raising=False)
    llm = LlmStream(_settings("https://opencode.ai/zen/go/v1"))
    session = _headers(llm).get("x-opencode-session")
    assert session and session.startswith("mall-ai-")


def test_other_channel_gets_no_session_header(monkeypatch):
    monkeypatch.delenv("MALL_AI_LLM_SESSION_ID", raising=False)
    llm = LlmStream(_settings("https://api.stepfun.com/v1"))
    assert "x-opencode-session" not in _headers(llm)


def test_explicit_session_id_wins(monkeypatch):
    monkeypatch.setenv("MALL_AI_LLM_SESSION_ID", "fixed-session")
    llm = LlmStream(_settings("https://api.stepfun.com/v1"))
    assert _headers(llm)["x-opencode-session"] == "fixed-session"
