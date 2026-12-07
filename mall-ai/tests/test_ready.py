# -*- coding: utf-8 -*-
"""A-P1 就绪检查：GET /ready 的三项判断、失败原因与超时上限。

用 `build_app` 夹具装配应用（不走 lifespan），三项检查按真正的接缝替换，测试不连真库、不写真实
checkpoint 目录：
- 配置检查走真实 `_config_loaded`（只判字段有无）；
- 目录检查把 `_checkpoint_dir` 指到临时目录（真写探针文件，验证"可写/不可写"两条路）；
- 数据库检查把 `_db_ping` 换成可控替身（真连库只在手工打枪那一档做）。

失败原因断言到 `reasons` 列表：`config_missing` / `checkpoint_unwritable` / `db_unreachable`
是稳定字符串，网关和守护进程按它分流，不允许拼异常文本。
"""

from __future__ import annotations

import dataclasses
import time

import httpx

import app.main as app_main
from conftest import make_settings


async def _get_ready(app) -> httpx.Response:
    """真走一次 ASGI 调 /ready（与生产同一处理函数）。"""
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        return await c.get("/ready")


def _ready_app(build_app, monkeypatch, tmp_path, *, db_ok: bool = True,
               check_db: bool = True, timeout: float = 1.0):
    """装配一枚三项都可控的应用：目录指到临时路径，数据库结果由 `db_ok` 决定。"""
    app = build_app()
    settings = dataclasses.replace(app.state.settings,
                                   readiness_check_db=check_db,
                                   readiness_timeout_seconds=timeout)
    app.state.settings = settings
    monkeypatch.setattr(app_main, "_checkpoint_dir", lambda s: tmp_path / "ckpt")
    monkeypatch.setattr(app_main, "_db_ping", lambda s: db_ok)
    return app


async def test_ready_returns_200_when_all_three_checks_pass(build_app, monkeypatch, tmp_path):
    """三项全过 → 200 + ready=True；探针文件用完即删，不在目录里留垃圾。"""
    app = _ready_app(build_app, monkeypatch, tmp_path)

    resp = await _get_ready(app)

    assert resp.status_code == 200
    assert resp.json()["data"] == {"ready": True}
    assert list((tmp_path / "ckpt").iterdir()) == [], "探针文件必须删干净"


async def test_db_unreachable_returns_503_with_stable_reason(build_app, monkeypatch, tmp_path):
    """查库失败 → 503 + reasons=[db_unreachable]（不返回 200 假装能用）。"""
    app = _ready_app(build_app, monkeypatch, tmp_path, db_ok=False)

    resp = await _get_ready(app)

    assert resp.status_code == 503
    assert resp.json()["code"] == 50301
    assert resp.json()["data"]["reasons"] == ["db_unreachable"]


async def test_checkpoint_unwritable_returns_503(build_app, monkeypatch, tmp_path):
    """checkpoint 目录建不出来（这里让它的父级是一个文件）→ 503 + checkpoint_unwritable。"""
    blocked = tmp_path / "blocked"
    blocked.write_text("这个文件占住了目录位置", encoding="utf-8")
    app = build_app()
    app.state.settings = dataclasses.replace(app.state.settings, readiness_check_db=True)
    monkeypatch.setattr(app_main, "_checkpoint_dir", lambda s: blocked / "data")
    monkeypatch.setattr(app_main, "_db_ping", lambda s: True)

    resp = await _get_ready(app)

    assert resp.status_code == 503
    assert "checkpoint_unwritable" in resp.json()["data"]["reasons"]


async def test_config_missing_returns_503(build_app, monkeypatch, tmp_path):
    """必填字段为空（模拟配置没装载）→ 503 + config_missing。"""
    app = _ready_app(build_app, monkeypatch, tmp_path)
    app.state.settings = dataclasses.replace(app.state.settings, llm_base_url="")

    resp = await _get_ready(app)

    assert resp.status_code == 503
    assert resp.json()["data"]["reasons"] == ["config_missing"]


async def test_check_db_false_skips_probe(build_app, monkeypatch, tmp_path):
    """开关关掉时不碰数据库：替身被调用就失败，证明真的跳过了。"""
    app = _ready_app(build_app, monkeypatch, tmp_path, check_db=False)

    def _must_not_be_called(settings):
        raise AssertionError("mall.ai.readiness.check-db=false 时不该探测数据库")

    monkeypatch.setattr(app_main, "_db_ping", _must_not_be_called)

    resp = await _get_ready(app)

    assert resp.status_code == 200


async def test_slow_db_probe_is_cut_off_by_timeout(build_app, monkeypatch, tmp_path):
    """探库卡住时按超时判失败，不让 /ready 无限等（这里给 0.1 秒、替身睡 0.5 秒）。"""
    app = _ready_app(build_app, monkeypatch, tmp_path, timeout=0.1)

    def _slow(settings):
        time.sleep(0.5)
        return True

    monkeypatch.setattr(app_main, "_db_ping", _slow)

    started = time.monotonic()
    resp = await _get_ready(app)
    elapsed = time.monotonic() - started

    assert resp.status_code == 503
    assert resp.json()["data"]["reasons"] == ["db_unreachable"]
    assert elapsed < 0.45, f"请求用时 {elapsed:.2f}s，超时上限没生效"


def test_config_loaded_treats_empty_settings_as_missing():
    """配置判定的最小单位：None 与空必填字段都算未装载（与端点解耦的一条）。"""
    assert app_main._config_loaded(None) is False
    assert app_main._config_loaded(make_settings()) is True
    assert app_main._config_loaded(dataclasses.replace(make_settings(), portal_base_url="")) is False
