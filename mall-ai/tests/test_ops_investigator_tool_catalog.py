# -*- coding: utf-8 -*-
"""调查员话术测试：话术必须渲染「工具名 + 参数清单」。

防的缺口：`ops_investigators._build_messages` 曾只渲染工具名，而 `ops_tools._validate_params`
要求参数键集精确相等——白名单里的工具大多需要模型从未被告知的参数（如 `limit`），
真实模型的工具调用因此全部被拒，诊断拿不到证据，最终没有计划可起草，端到端走不到 `RESOLVED`。

本文件两个断言面：
① 逐域逐工具检查话术里那条工具行列出了该工具的全部参数名；
② 话术给出的键集必须恰好是校验器接受的键集（给齐不判非法 / 少一键即判非法）——防话术与校验器两处漂移。
"""

from __future__ import annotations

import asyncio
import re

import pytest

from app import ops_state
from app.agents import ops_investigators
from app.tools import ops_tools

INCIDENT = {"incident_no": "INC-M7M-1", "type": "PAY_ORDER_MISMATCH", "severity": 2,
            "title": "支付迟到", "order_sn": "SO-M7M-1", "order_id": 11,
            "detected_at": "2026-10-16T00:00:00"}

_PARAM_LINE = re.compile(r"-\s+(\S+)\s+params:\s*(.*)$")


def _task(domain: str) -> ops_state.TaskSpec:
    return ops_state.TaskSpec(task_id=f"{domain.lower()}-inv", domain=domain,
                              objective="核验", tool_hints=[])


def _user_text(domain: str, tools) -> str:
    messages = ops_investigators._build_messages(domain, INCIDENT, _task(domain), tools)
    return "\n".join(m["content"] for m in messages)


def _catalog(text: str) -> dict[str, str]:
    """从话术里抽出 `- <工具名>  params: …` 的逐行映射（工具名 → 参数串）。"""
    out: dict[str, str] = {}
    for raw in text.splitlines():
        m = _PARAM_LINE.match(raw.strip())
        if m:
            out[m.group(1)] = m.group(2)
    return out


@pytest.mark.parametrize("domain", ["A", "B", "C", "D", "E"])
def test_investigator_catalog_lists_every_tool_with_all_its_params(domain):
    """白名单里每个工具都在话术中占一行，且列出它的全部参数名（此前只列名、参数缺失）。"""
    tools = ops_tools.build_domain_tools(domain)          # 无依赖：装配即得白名单工具集
    assert tools, f"域 {domain} 应有白名单工具（阳性对照，防空集恒真）"
    catalog = _catalog(_user_text(domain, tools))
    assert set(catalog) == set(tools), f"{domain} 话术工具集与装配集不符：{catalog.keys()}"
    for name in tools:
        for param in ops_tools.tool_param_names(name):
            assert param in catalog[name], f"{domain} 的 {name} 缺参数 {param}（行={catalog[name]!r}）"


def test_catalog_renders_json_schema_next_to_params():
    """P2-2：每行除 params 外还带 JSON Schema（键集/类型/上限），与 `tool_schema` 同源。"""
    tools = ops_tools.build_domain_tools("C")
    text = _user_text("C", tools)
    line = next(raw for raw in text.splitlines() if "db_readonly:stock_snapshot" in raw)
    assert "schema:" in line
    assert '"sku_id"' in line and '"additionalProperties": false' in line


def test_catalog_can_drop_schema_for_ab(monkeypatch):
    """P2-3 金额族 A/B 的对照臂：显式关 schema 后 params 仍在、schema 整段消失。"""
    monkeypatch.setattr(ops_investigators, "TOOL_SCHEMA_IN_PROMPT", False)
    text = _user_text("C", ops_tools.build_domain_tools("C"))
    line = next(raw for raw in text.splitlines() if "db_readonly:stock_snapshot" in raw)
    assert "params:" in line and "sku_id" in line
    assert "schema:" not in line


def test_rendered_params_match_validator_key_set():
    """话术键集与校验器接受键集一致：给齐不判 invalid-params；少一键必现 invalid-params。"""
    for domain in ("A", "B", "C", "D", "E"):
        for name, call in ops_tools.build_domain_tools(domain).items():
            params = ops_tools.tool_param_names(name)
            good = {p: ("SO-x" if p in ("order_sn", "query") else 1) for p in params}
            res_good = asyncio.run(call(dict(good)))
            assert not str(res_good.get("reason") or "").startswith("invalid-params"), \
                f"{name} 给齐渲染的键仍被判非法（话术与校验器不一致）：{res_good}"
            if params:
                dropped = {k: v for k, v in good.items() if k != params[0]}
                res_bad = asyncio.run(call(dropped))
                assert str(res_bad.get("reason") or "").startswith("invalid-params"), \
                    f"{name} 少给键 {params[0]} 竟未被判非法：{res_bad}"
