"""内部令牌校验必须走恒定时间比较（防时序侧信道）。

正确/错误/缺失凭据对应 200/401 的行为，各功能测试里已经覆盖；这个文件补的是结构层面：
四个主服务的内部接口和 rerank 侧车的守卫，比较那一步必须真的调用 `hmac.compare_digest`。
做法是把 `hmac.compare_digest` 换成一个永远返回 False 的同签名替身，那么带着正确凭据也必须得到 401。
如果实现退回用 `!=` 比较，替身不会被调用，正确凭据照样 200，这一组断言就会失败。
另一条对照用真实的 `compare_digest` 走一遍并得到 200，确认上面的失败不是把接口整个打死造成的。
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
    """四个内部接口逐个验证：换成恒假替身后，带正确令牌也必须 401，并且替身真的被调用过。"""
    calls: list = []
    monkeypatch.setattr(app_main.hmac, "compare_digest", _deny_with_log(calls))
    app = build_app()

    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        r = await c.post(path, headers={"X-Mall-Internal-Token": INTERNAL_TOKEN}, json=payload)

    assert r.status_code == 401, f"{path}：正确凭据 + 替身恒假 ⇒ 必须 401，实得 {r.status_code}"
    assert calls, f"{path}：守卫没走 compare_digest（还是 `!=` 或没接上）"


async def test_correct_token_passes_and_a_one_char_off_token_is_rejected(build_app, monkeypatch):
    """正向对照加一个反向半：真的 `compare_digest` 在链上时正确凭据得 200，差一个字符得 401
    （这样实现写成恒为真也过不去）。"""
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
    """rerank 侧车同样要求恒定时间比较：换上恒假替身时正确凭据也返回 401。
    改前它只在错误令牌时返回 401，正确令牌会落到下一道检查变成 503。"""
    calls: list = []
    monkeypatch.setattr(rs.hmac, "compare_digest", _deny_with_log(calls))
    monkeypatch.setattr(rs, "INTERNAL_TOKEN", "sekrit")
    monkeypatch.setattr(rs, "MODEL_DIR", tmp_path / "not-there")

    resp = TestClient(rs.app).post("/rerank", json={"query": "q", "documents": ["a"]},
                                   headers={"X-Mall-Internal-Token": "sekrit"})

    assert resp.status_code == 401
    assert calls, "rerank 守卫没走 compare_digest"
