"""系统提示词外置：正文在 `app/prompts/ops/*.txt`，代码只引用常量。

改提示词只改文本文件，不再改 Python 字符串；加载期校验缺文件/空文件 fail-loud。
"""

from __future__ import annotations

from pathlib import Path

_DIR = Path(__file__).resolve().parent / "ops"


def load_prompt(name: str) -> str:
    path = _DIR / f"{name}.txt"
    text = path.read_text(encoding="utf-8").rstrip("\n")
    if not text.strip():
        raise RuntimeError(f"提示词文件为空：{path}")
    return text


COORDINATOR_SYSTEM = load_prompt("coordinator_system")
ANALYST_SYSTEM = load_prompt("analyst_system")
PLANNER_SYSTEM = load_prompt("planner_system")
OUTPUT_CONTRACT = load_prompt("output_contract")
INVESTIGATOR_SYSTEM_PROMPTS = {
    domain: load_prompt(f"investigator_{domain}") + OUTPUT_CONTRACT
    for domain in ("A", "B", "C", "D", "E")
}
