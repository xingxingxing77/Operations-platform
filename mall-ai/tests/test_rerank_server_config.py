"""批72-补（2026-10-01）：L1 精排 sidecar 的量化档位解析与 /health 暴露。

为什么这几条值得留在主套件里：`rerank_server/` 是**可选**组件（torch 不在主 requirements），
但**这个文件不 import torch** —— 它只钉「档位怎么解析」「档位有没有从 /health 露出来」这两件
纯逻辑，坏掉的表现恰恰是"静默用了错的档"或"运维看不到用了哪一档"。
真正的延迟/质量读数（fp32 vs int8 的 2.20× 与排名不变）是**一次性实测**，进不了 CI，取证在 `logs/`。
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from rerank_server import server as rs


def test_default_mode_is_int8():
    """缺省/空 ⇒ int8（延迟是卡上那条未达标项，缺省就该是修好的那一档）。"""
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
    """未知档位当场报错 —— ⛔ 不许静默挑一个近似档（与主服务「缺配置起不来」同口径）。"""
    with pytest.raises(ValueError, match="MALL_RERANK_QUANTIZE"):
        rs.resolve_quantize_mode("fp16")
    with pytest.raises(ValueError, match="MALL_RERANK_QUANTIZE"):
        rs.resolve_quantize_mode("qint8-style")


def test_module_level_mode_matches_env_default():
    """模块级常量必须是**解析后的**档位（解析函数被绕过 ⇒ 这里红）。"""
    assert rs.QUANTIZE_MODE == rs.resolve_quantize_mode(rs.QUANTIZE_MODE)
    assert rs.QUANTIZE_MODE in rs.QUANTIZE_MODES


def test_health_exposes_quantize_mode_and_state():
    """运维要能从 /health 看见「配的哪一档 / 实际量化成没成」——这是回落可被发现的前提。"""
    body = TestClient(rs.app).get("/health").json()
    assert body["code"] == 200
    assert body["quantizeMode"] == rs.QUANTIZE_MODE
    assert "quantized" in body and "quantizeError" in body
