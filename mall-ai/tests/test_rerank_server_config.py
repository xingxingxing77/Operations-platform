"""L1 精排 sidecar 的量化档位解析与 /health 暴露的测试。

为什么这几条值得留在主套件里：`rerank_server/` 是可选组件（torch 不在主 requirements），
但这个文件也不 import torch——它只验证两件纯逻辑：档位怎么解析、档位有没有从 /health 暴露出来。
这两处坏掉的表现为"静默使用了错误的档位"或"运维看不到当前用了哪一档"。
真正的延迟/质量对比（fp32 与 int8）是一次性人工实测，无法进 CI，因此不在本文件断言。
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from rerank_server import server as rs


def test_default_mode_is_int8():
    """未配置或空白时默认 int8（int8 是延迟优化后的推荐档位，应作为缺省）。"""
    assert rs.resolve_quantize_mode(None) == "int8"
    assert rs.resolve_quantize_mode("") == "int8"
    assert rs.resolve_quantize_mode("   ") == "int8"


def test_explicit_modes_are_normalised():
    """大小写与首尾空白不该改变档位。"""
    assert rs.resolve_quantize_mode("none") == "none"
    assert rs.resolve_quantize_mode("NONE") == "none"
    assert rs.resolve_quantize_mode("  none  ") == "none"
    assert rs.resolve_quantize_mode("int8") == "int8"
    assert rs.resolve_quantize_mode("INT8") == "int8"


def test_unknown_mode_fails_loud_per_setting():
    """未知档位当场报错，不允许静默退化成近似档位（与主服务「缺配置就启动失败」的显式失败原则一致）。"""
    with pytest.raises(ValueError, match="MALL_RERANK_QUANTIZE"):
        rs.resolve_quantize_mode("fp16")
    with pytest.raises(ValueError, match="MALL_RERANK_QUANTIZE"):
        rs.resolve_quantize_mode("qint8-style")


def test_module_level_mode_matches_env_default():
    """模块级常量必须经过解析函数归一（如果哪里绕过了归一逻辑，这条断言会失败）。"""
    assert rs.QUANTIZE_MODE == rs.resolve_quantize_mode(rs.QUANTIZE_MODE)
    assert rs.QUANTIZE_MODE in rs.QUANTIZE_MODES


def test_health_exposes_quantize_mode_and_state():
    """运维要能从 /health 看见「配的哪一档 / 实际量化成没成」——这是回落可被发现的前提。"""
    body = TestClient(rs.app).get("/health").json()
    assert body["code"] == 200
    assert body["quantizeMode"] == rs.QUANTIZE_MODE
    assert "quantized" in body and "quantizeError" in body


# ---------- 未配置内部令牌 = fail-closed（不允许匿名提供服务） ----------


def test_missing_token_fails_closed(monkeypatch, tmp_path):
    """未配置令牌时守卫必须直接返回 503，而不是跳过校验让匿名请求调用这个高 CPU 开销接口。
    调用方（app/retrieval/rerank.py）看到非 200 会走熔断回落。

    `MODEL_DIR` 指向不存在的路径，是为了把"是否通过令牌守卫"与"模型是否存在"两类 503 区分开：
    不这样做的话，通过守卫的请求会真的调用 `_load()` 加载模型，在某些环境里导致进程崩溃。"""
    monkeypatch.setattr(rs, "INTERNAL_TOKEN", "")
    monkeypatch.setattr(rs, "MODEL_DIR", tmp_path / "not-there")
    resp = TestClient(rs.app).post("/rerank", json={"query": "q", "documents": ["a"]})
    assert resp.status_code == 503, f"未配凭据还敢服务：{resp.status_code}"
    assert "凭据" in resp.json()["detail"], f"这一发是被模型目录挡的（守卫没生效）：{resp.json()}"


def test_wrong_token_401_and_correct_token_passes_the_guard(monkeypatch, tmp_path):
    """配置了令牌后：缺令牌或错令牌一律 401；令牌正确则通过守卫，落到下一道检查
    （模型目录不存在 ⇒ 503）。分别断言两类响应，证明 401 的判定确实依赖令牌内容。"""
    monkeypatch.setattr(rs, "INTERNAL_TOKEN", "sekrit")
    monkeypatch.setattr(rs, "MODEL_DIR", tmp_path / "not-there")
    client = TestClient(rs.app)
    assert client.post("/rerank", json={"query": "q", "documents": ["a"]}).status_code == 401, \
        "缺凭据却进了模型路径"
    assert client.post("/rerank", json={"query": "q", "documents": ["a"]},
                       headers={"X-Mall-Internal-Token": "wrong"}).status_code == 401
    ok = client.post("/rerank", json={"query": "q", "documents": ["a"]},
                     headers={"X-Mall-Internal-Token": "sekrit"})
    assert ok.status_code == 503 and "模型目录" in ok.json()["detail"]
