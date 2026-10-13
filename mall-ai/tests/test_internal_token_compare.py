"""批342 · 内部凭据比对换恒时（台账 `plan/09` §6 B 段 21 行）。

行为面（对/错/缺凭据 ⇒ 200/401）在各自功能测试里早有；本文件补的是**结构性那一格**：
四个主服务内部口与 rerank 侧车的守卫，比较必须**真的走 `hmac.compare_digest`**。
做法 = 把 `hmac.compare_digest` 换成"永远返回 False"的同形替身 ⇒ 带着**正确**凭据也必须 401。
⇒ 若实现退回 `!=`（只比行为的等价写法），替身不会被调用、正确凭据照样 200 ⇒ 本判据红。
阳性对照：真 `compare_digest` 走一遍 ⇒ 200（防"把口打死"式假绿）。
"""
from __future__ import annotations

import hmac

import httpx
import pytest
from fastapi.testclient import TestClient

import app.main as app_main
import rerank_server.server as rs
from app.cost import LEDGER
from conftest import INTERNAL_TOKEN

ENDPOINTS = [
    ("/analysis/comment",
     {"commentId": 7, "productId": 27, "productName": "小米8", "content": "很好用", "star": 5}),
    ("/analysis/reply-suggestion",
     {"commentId": 7001, "content": "很好用", "productName": "小米耳机"}),
    ("/analysis/summary",
     {"productId": 27, "analyzedCount": 0}),
    ("/text2sql/query",
     {"question": "卖得最好的 5 个商品是什么"}),
]


def _deny_with_log(calls: list):
    def deny(a, b):
        calls.append((a, b))
        return False
    return deny


@pytest.mark.parametrize("path,payload", ENDPOINTS, ids=[p for p, _ in ENDPOINTS])
async def test_every_internal_gate_goes_through_compare_digest(build_app, monkeypatch, path, payload):
    calls: list = []
    monkeypatch.setattr(app_main.hmac, "compare_digest", _deny_with_log(calls))
    app = build_app()

    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        r = await c.post(path, headers={"X-Mall-Internal-Token": INTERNAL_TOKEN}, json=payload)

    assert r.status_code == 401, f"{path}：正确凭据 + 替身恒假 ⇒ 必须 401，实得 {r.status_code}"
    assert calls, f"{path}：守卫没走 compare_digest（还是 `!=` 或没接上）"


async def test_correct_token_passes_and_a_one_char_off_token_is_rejected(build_app, monkeypatch):
    """阳性对照 + 负半：真 `compare_digest` 在链上 ⇒ 正确 200；差一个字符 401（防"恒真"实现）。"""
    seen: list = []
    real = hmac.compare_digest

    def spy(a, b):
        seen.append((a, b))
        return real(a, b)

    monkeypatch.setattr(app_main.hmac, "compare_digest", spy)
    app = build_app()
    near_miss = INTERNAL_TOKEN[:-1] + ("x" if INTERNAL_TOKEN[-1] != "x" else "y")

    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        ok = await c.post("/analysis/summary", headers={"X-Mall-Internal-Token": INTERNAL_TOKEN},
                          json={"productId": 27, "analyzedCount": 0})
        bad = await c.post("/analysis/summary", headers={"X-Mall-Internal-Token": near_miss},
                           json={"productId": 27, "analyzedCount": 0})

    assert ok.status_code == 200 and seen, "正确凭据没走恒时比较/没放行"
    assert bad.status_code == 401, "差一个字符的凭据必须 401"


def test_rerank_gate_goes_through_compare_digest(monkeypatch, tmp_path):
    """rerank 侧车同口径：替身恒假 ⇒ 正确凭据也 401（改前 401 只挡错票，正确票落在下一道 503）。"""
    calls: list = []
    monkeypatch.setattr(rs.hmac, "compare_digest", _deny_with_log(calls))
    monkeypatch.setattr(rs, "INTERNAL_TOKEN", "sekrit")
    monkeypatch.setattr(rs, "MODEL_DIR", tmp_path / "not-there")

    resp = TestClient(rs.app).post("/rerank", json={"query": "q", "documents": ["a"]},
                                   headers={"X-Mall-Internal-Token": "sekrit"})

    assert resp.status_code == 401
    assert calls, "rerank 守卫没走 compare_digest"
