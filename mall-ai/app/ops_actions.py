# -*- coding: utf-8 -*-
"""MallOps 起草侧动作注册表读取（M10 卡起草侧件；唯一真源 = `document/ops/actions.yaml`，⛔ 内置清单）。

纪律（09 §3 边界②）：动作名单只有一份来源——本模块**只读**盘上注册表，⛔ 不缓存第二份内容、⛔ 不写它。
起草白名单 = `enabled=true` 的 `action_id`（注册 ≠ 允许执行，8.53）；被禁用动作连同 `status_reason` 回显给起草侧拒因。
路径解析与 Java 侧 `ActionRegistry` 同一条 cwd 纪律（`../` → `./` 两候选），可用参数或环境变量 `MALL_OPS_ACTIONS_PATH` 覆盖。
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any, Mapping

import yaml


class ActionsFileError(RuntimeError):
    """注册表文件缺失/形状非法——fail-loud（⛔ 不给内置降级清单）。"""


def resolve_actions_path(configured: str | None = None) -> Path:
    """找注册表文件：显式参数 > 环境变量 > 两个候选（cwd = 模块目录或仓库根）。"""
    explicit = (configured or os.environ.get("MALL_OPS_ACTIONS_PATH") or "").strip()
    if explicit:
        path = Path(explicit)
        if not path.is_file():
            raise ActionsFileError(f"注册表文件不存在：{path}")
        return path
    for candidate in (Path("..", "document", "ops", "actions.yaml"),
                      Path("document", "ops", "actions.yaml")):
        if candidate.is_file():
            return candidate
    raise ActionsFileError("找不到 document/ops/actions.yaml（试过 ../ 与 ./；可用 MALL_OPS_ACTIONS_PATH 指定）")


def load_actions(configured: str | None = None) -> list[dict[str, Any]]:
    """读注册表全量动作（19 条真源；形状非法 fail-loud）。"""
    path = resolve_actions_path(configured)
    doc = yaml.safe_load(path.read_text(encoding="utf-8"))
    actions = doc.get("actions") if isinstance(doc, Mapping) else None
    if not isinstance(actions, list) or not actions:
        raise ActionsFileError(f"注册表形状非法（actions 必须是非空列表）：{path}")
    return [dict(item) for item in actions if isinstance(item, Mapping)]


def enabled_action_names(configured: str | None = None) -> frozenset[str]:
    """起草白名单 = `enabled=true` 的 action_id（⛔ 注册 ≠ 允许执行）。"""
    return frozenset(str(item.get("action_id")) for item in load_actions(configured)
                     if item.get("enabled") is True and item.get("action_id"))


def action_status(name: str, configured: str | None = None) -> dict[str, Any] | None:
    """按名取一条动作（起草拒因/判据用）；未注册 ⇒ None。"""
    for item in load_actions(configured):
        if item.get("action_id") == name:
            return item
    return None


def draft_spec(name: str, configured: str | None = None) -> dict[str, Any] | None:
    """起草所需的两格注册表字段：`risk_level`（服务端定档，⛔ 不信模型给的档位）+ `preconditions`（计划时快照）。

    白名单 = 本模块顶部那条「起草白名单 = `enabled=true` 的 `action_id`」：**未注册或未启用 ⇒ None**
    （04 §A6：Agent 引用注册表外的动作名一律拒；调用方据此**不落库**，⛔ 不发明默认档位）。
    """
    item = action_status(name, configured)
    if item is None or item.get("enabled") is not True:
        return None
    return {"risk_level": int(item.get("risk_level") or 0),
            "preconditions": [str(one) for one in item.get("preconditions") or []]}
