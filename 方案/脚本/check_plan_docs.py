#!/usr/bin/env python3
"""方案文档禁错自检（2026-12-29 统一审查后建）。

检查 `方案/` 下 Markdown 不得出现已证伪或已过期的字样/口径：
1. 错误表名 `ops_audit_log`（真实表是 `ops_audit_event`）；
2. 错误错误码 `OPS_INCIDENT_NOT_FOUND`（真实码是 `INCIDENT_NOT_FOUND`）；
3. 平铺包路径 `com/dev/mall/ops/`、`com.dev.mall.ops.`、`com/dev/mall/controller`（2026-12-25 已重组为业务域分层）；
4. 旧单链批次顺序（`AG-P3 → AG-P3b → AG-P4` / `AG-P3b → AG-P4`）与旧描述「13 张」（前端原型实际 9 张 PNG）；
5. 旧 `MallMysqlContainer` 路径 `com/dev/mall/it/MallMysqlContainer`（真实在 `com/dev/mall/portal/it/`）。

做法：读取 `方案/**/*.md`，逐行匹配；命中即打印 `文件:行号 命中词 片段` 并失败。
说明：知识库 `方案/知识库/08-代码文件放置与命名规则.md` 里「不允许新建 com.dev.mall.controller ...」属规则文本（故意提及禁用目录名），白名单放行。

用法（仓库根执行）：python 方案/脚本/check_plan_docs.py
退出码：0 全部通过；1 有命中。
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PLAN_DIR = ROOT / "方案"

# (正则, 说明)；命中即失败
BANS: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"ops_audit_log"), "错误表名：真实表是 ops_audit_event"),
    (re.compile(r"OPS_INCIDENT_NOT_FOUND"), "错误错误码：真实码是 INCIDENT_NOT_FOUND"),
    (re.compile(r"com/dev/mall/ops/"), "平铺包路径：应放 com/dev/mall/admin/ops/<子域>/"),
    (re.compile(r"com\.dev\.mall\.ops\."), "平铺包名：应放 com.dev.mall.admin.ops.<子域>"),
    (re.compile(r"com/dev/mall/controller"), "平铺 controller 路径：2026-12-25 已按业务域重组"),
    (re.compile(r"AG-P3\s*→\s*AG-P3b\s*→\s*AG-P4|AG-P3b\s*→\s*AG-P4"), "旧单链批次顺序：已统一为 M1/M2 里程碑"),
    (re.compile(r"13 张图|13张图|13 张截图"), "过期基线：前端原型实际 9 张 PNG"),
    (re.compile(r"com/dev/mall/it/MallMysqlContainer"), "过期路径：MallMysqlContainer 在 com/dev/mall/portal/it/"),
]

# 规则文本白名单（文件相对路径 + 行内必须含这些词才放行）
WHITELIST: dict[str, tuple[str, ...]] = {
    # 规则原文会列举被禁的平铺目录名，属正当说明
    "知识库/08-代码文件放置与命名规则.md": ("不允许", "不得", "禁止"),
    "README.md": ("禁用", "错误", "平铺", "旧"),
}


def main() -> int:
    hits: list[str] = []
    for path in sorted(PLAN_DIR.rglob("*.md")):
        rel = path.relative_to(PLAN_DIR).as_posix()
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except OSError as exc:
            hits.append(f"{rel}: 读取失败 {exc}")
            continue
        wl = WHITELIST.get(rel, ())
        for lineno, line in enumerate(lines, 1):
            if wl and any(w in line for w in wl):
                continue
            for pattern, reason in BANS:
                m = pattern.search(line)
                if m:
                    hits.append(f"{rel}:{lineno} [{m.group(0)}] {reason}")
    if hits:
        print("PLAN_DOCS_FAILED")
        for h in hits:
            print(" -", h)
        print(f"共 {len(hits)} 处命中；先修文档再提交。")
        return 1
    print("PLAN_DOCS_OK 方案文档禁错自检通过（9 类禁用词零命中）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
