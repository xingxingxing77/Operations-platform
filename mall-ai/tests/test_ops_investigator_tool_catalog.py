# -*- coding: utf-8 -*-
"""MO-M7m（7f-E 甲）判据：调查员话术必须渲染「工具名 + 参数清单」。

缺口（7f-E，MO-M7k 首次定位）：`ops_investigators._build_messages` 只渲染工具**名**
（该文件 `limit` 出现 0 次），而 `ops_tools._validate_params` 要求**键集精确相等**
⇒ 9 只工具里 7 只要模型从未被告知的参数 ⇒ 真模型 6/6 工具调用被拒 ⇒ 诊断零证据
⇒ `recommended_action=null` ⇒ 无计划可起草 ⇒ 端到端到不了 `RESOLVED`。

本文件两格：
① 逐域逐工具断言话术里那条工具行列出了该工具的**全部**参数名；
② 话术给出的键集必须**恰**是校验器接受的键集（给齐不判非法 / 少一键即判非法）——防话术与校验器两处漂。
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
    """抽出话术里 `- <工具名>  params: …` 的逐行映射（工具名 → 参数串）。"""
    out: dict[str, str] = {}
    for raw in text.splitlines():
        m = _PARAM_LINE.match(raw.strip())
        if m:
            out[m.group(1)] = m.group(2)
    return out


@pytest.mark.parametrize("domain", ["A", "B", "C", "D", "E"])
def test_investigator_catalog_lists_every_tool_with_all_its_params(domain):
    """① 白名单每一工具都有一行、且列出它的**全部**参数名（7f-E：此前只列名、参数全缺）。"""
    tools = ops_tools.build_domain_tools(domain)          # 无依赖：装配即得白名单工具集
    assert tools, f"域 {domain} 应有白名单工具（阳性对照，防空集恒真）"
    catalog = _catalog(_user_text(domain, tools))
    assert set(catalog) == set(tools), f"{domain} 话术工具集与装配集不符：{catalog.keys()}"
    for name in tools:
        for param in ops_tools.tool_param_names(name):
            assert param in catalog[name], f"{domain} 的 {name} 缺参数 {param}（行={catalog[name]!r}）"


def test_rendered_params_match_validator_key_set():
    """② 话术键集 == 校验器接受键集：给齐 ⇒ 非 invalid-params；少一键 ⇒ invalid-params 必现。"""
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
