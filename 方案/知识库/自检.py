#!/usr/bin/env python3
"""方案/知识库 结构自检（2026-12-27 建）。

检查四件事：
1. 方案/知识库/ 下 9 份必需文件齐全（README + 01~08），且没有清单外的顶层 Markdown；
2. 9 份文档内的相对 Markdown 链接目标存在（外部 http/mailto/纯锚点跳过）；
3. 三个入口（AGENTS.md、方案/README.md、方案/01-统一任务栏.md）都引用了知识库，且都写明「按需查」；
   知识库 README 有「按需查找」触发索引表；
4. 知识库文档不出现已结束的过期状态字样（待批准 / 执行中 / 未推送）；
   专名「修复审批与执行中心」不算。

用法（仓库根执行）：python 方案/知识库/自检.py
退出码 0 全部通过；1 有失败项。
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
KB = Path(__file__).resolve().parent

REQUIRED = [
    "README.md",
    "01-规矩与禁做清单.md",
    "02-重大决策与架构演变.md",
    "03-失败回放与踩坑.md",
    "04-功能实现方式与先例.md",
    "05-当前架构与数据流.md",
    "06-路线图与未立项.md",
    "07-指标文档.md",
    "08-代码文件放置与命名规则.md",
]
ENTRY_FILES = [
    ROOT / "AGENTS.md",
    ROOT / "方案" / "README.md",
    ROOT / "方案" / "01-统一任务栏.md",
]
STALE = ["待批准", "执行中", "未推送"]
# 需要排除的过期字样「执行中」的合法专名：修复审批与执行中心
STALE_EXCEPT = re.compile(r"修复审批与执行中心|与执行中心")
LINK_RE = re.compile(r"\[[^\]]*\]\(([^)]+)\)")


def check_structure(errors: list[str]) -> None:
    present = sorted(p.name for p in KB.glob("*.md"))
    for name in REQUIRED:
        if name not in present:
            errors.append(f"缺少知识库文件: 方案/知识库/{name}")
    extra = [n for n in present if n not in REQUIRED]
    if extra:
        errors.append(f"方案/知识库/ 出现清单外 Markdown: {extra}")


def check_links(errors: list[str]) -> None:
    for path in KB.glob("*.md"):
        text = path.read_text(encoding="utf-8")
        for m in LINK_RE.finditer(text):
            link = m.group(1).strip()
            if link.startswith(("http://", "https://", "mailto:", "#")):
                continue
            target = (path.parent / link.split("#", 1)[0]).resolve()
            if not target.exists():
                errors.append(f"链接失效: 方案/知识库/{path.name} -> {link}")


def check_entries(errors: list[str]) -> None:
    for path in ENTRY_FILES:
        if not path.is_file():
            errors.append(f"入口文件不存在: {path.relative_to(ROOT)}")
            continue
        text = path.read_text(encoding="utf-8")
        if "知识库" not in text:
            errors.append(f"入口未引用知识库: {path.relative_to(ROOT)}")
        if "按需" not in text:
            errors.append(f"入口未写明知识库按需查（不进开工必读顺序）: {path.relative_to(ROOT)}")
    readme = KB / "README.md"
    if readme.is_file() and "按需查找" not in readme.read_text(encoding="utf-8"):
        errors.append("知识库 README 缺少「按需查找」触发索引表")


def check_stale(errors: list[str]) -> None:
    for path in KB.glob("*.md"):
        for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            # 维护规则/清理说明行本身会提到过期字样，跳过
            if any(k in line for k in ("维护规则", "过期", "清理", "不留")):
                continue
            cleaned = STALE_EXCEPT.sub("", line)
            for word in STALE:
                if word in cleaned:
                    errors.append(
                        f"过期字样: 方案/知识库/{path.name}:{lineno} 含“{word}”"
                    )


def main() -> int:
    errors: list[str] = []
    check_structure(errors)
    check_links(errors)
    check_entries(errors)
    check_stale(errors)
    if errors:
        print("KB_CHECK_FAILED")
        for e in errors:
            print(" -", e)
        return 1
    print("KB_CHECK_OK 9 份齐全 · 链接有效 · 入口已引用且写明按需查 · 按需查找表在 · 无过期状态字样")
    return 0


if __name__ == "__main__":
    sys.exit(main())
