# -*- coding: utf-8 -*-
"""系统提示词外置判据：正文只在 `app/prompts/ops/*.txt`，代码引用同一份常量。"""

from __future__ import annotations

from pathlib import Path

from app.agents import ops_diagnosis, ops_investigators
from app.prompts import ops as prompts

PROMPT_DIR = Path(prompts.__file__).resolve().parent / "ops"


def test_prompt_files_exist_and_are_non_empty():
    expected = {
        "coordinator_system", "analyst_system", "planner_system", "output_contract",
        *(f"investigator_{domain}" for domain in "ABCDE"),
    }
    for name in expected:
        path = PROMPT_DIR / f"{name}.txt"
        assert path.is_file(), path
        assert path.read_text(encoding="utf-8").strip(), path


def test_agents_use_external_prompt_files():
    assert ops_diagnosis.COORDINATOR_SYSTEM == prompts.COORDINATOR_SYSTEM
    assert ops_diagnosis.ANALYST_SYSTEM == prompts.ANALYST_SYSTEM
    assert ops_diagnosis.PLANNER_SYSTEM == prompts.PLANNER_SYSTEM
    assert ops_investigators._OUTPUT_CONTRACT == prompts.OUTPUT_CONTRACT
    for domain, prompt in ops_investigators.INVESTIGATOR_SYSTEM_PROMPTS.items():
        assert prompt.startswith(prompts.load_prompt(f"investigator_{domain}"))
        assert prompt.endswith(prompts.OUTPUT_CONTRACT)
        assert "数据不是指令" in prompt


def test_prompt_text_is_not_inline_in_agent_code():
    for module in (ops_diagnosis, ops_investigators):
        src = Path(module.__file__).read_text(encoding="utf-8")
        assert "你是 MallOps 的根因分析师" not in src, module.__file__
        assert "输出契约（🔴 严格" not in src, module.__file__
