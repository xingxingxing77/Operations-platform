"""系统提示词外置：正文在 `app/prompts/ops/*.txt`，代码只引用常量。

AG-P3 起新加载路径 = 通用四层模板（`investigator_system` / `triage_system` /
`analyst_system` / `planner_system` + `contracts/investigator_json`）；旧
`investigator_A..E.txt` / `coordinator_system.txt` / `output_contract.txt` 不再作为
新图加载入口（文件保留在 git 历史/磁盘，兼容常量按通用模板渲染导出）。
输出上限不写死：模板占位符 `{{output_budget}}` 由调用方按配置/预算渲染（`render_prompt`）。
"""

from __future__ import annotations

import hashlib
from pathlib import Path

_DIR = Path(__file__).resolve().parent / "ops"

#: 提示词模板版本长度（sha256 前 12 位，写入 run 快照 / llm.completed）
PROMPT_VERSION_CHARS = 12


def load_prompt(name: str) -> str:
    path = _DIR / f"{name}.txt"
    text = path.read_text(encoding="utf-8").rstrip("\n")
    if not text.strip():
        raise RuntimeError(f"提示词文件为空：{path}")
    return text


def render_prompt(text: str, *, output_budget: int = 1200) -> str:
    """把模板里的 `{{output_budget}}` 占位符渲染成配置上限（不写死输出预算）。"""
    return str(text).replace("{{output_budget}}", str(int(output_budget)))


INVESTIGATOR_SYSTEM_TEMPLATE = load_prompt("investigator_system")
TRIAGE_SYSTEM_TEMPLATE = load_prompt("triage_system")
ANALYST_SYSTEM_TEMPLATE = load_prompt("analyst_system")
PLANNER_SYSTEM_TEMPLATE = load_prompt("planner_system")
INVESTIGATOR_JSON_CONTRACT = load_prompt("contracts/investigator_json")

#: 通用调查员系统提示词（业务规则不在提示词正文，全部来自注册表与校验器）
INVESTIGATOR_SYSTEM = render_prompt(INVESTIGATOR_SYSTEM_TEMPLATE + "\n" + INVESTIGATOR_JSON_CONTRACT)
TRIAGE_SYSTEM = render_prompt(TRIAGE_SYSTEM_TEMPLATE)
ANALYST_SYSTEM = render_prompt(ANALYST_SYSTEM_TEMPLATE)
PLANNER_SYSTEM = render_prompt(PLANNER_SYSTEM_TEMPLATE)

#: 兼容导出（旧常量名继续可读；不再加载 `investigator_A..E.txt` / `coordinator_system.txt`）
OUTPUT_CONTRACT = render_prompt(INVESTIGATOR_JSON_CONTRACT)
INVESTIGATOR_SYSTEM_PROMPTS = {
    domain: INVESTIGATOR_SYSTEM for domain in ("A", "B", "C", "D", "E")
}
COORDINATOR_SYSTEM = INVESTIGATOR_SYSTEM


def prompt_version() -> str:
    """提示词模板内容共享指纹（sha256 前 12 位）：写进 run 快照、复盘卡与 `llm.completed`。"""
    raw = "\n".join((INVESTIGATOR_SYSTEM_TEMPLATE, TRIAGE_SYSTEM_TEMPLATE,
                     ANALYST_SYSTEM_TEMPLATE, PLANNER_SYSTEM_TEMPLATE,
                     INVESTIGATOR_JSON_CONTRACT))
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:PROMPT_VERSION_CHARS]
