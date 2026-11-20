# -*- coding: utf-8 -*-
"""MallOps 起草侧的动作注册表读取。唯一来源是文件 `document/ops/actions.yaml`，不在代码里内置清单。

纪律：动作名单只有一份来源。本模块只读盘上的注册表，不缓存第二份内容，也不写它。
起草白名单 = `enabled=true` 的 `action_id`（注册不等于允许执行）；
被禁用的动作会连同 `status_reason` 一起返回，供起草侧说明拒绝原因。
路径解析与 Java 侧 `ActionRegistry` 使用同样的工作目录规则（先试 `../` 再试 `./`），
可用显式参数或环境变量 `MALL_OPS_ACTIONS_PATH` 覆盖。
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any, Mapping

import yaml


class ActionsFileError(RuntimeError):
    """注册表文件缺失或形状非法时直接报错，不提供内置降级清单。"""


def resolve_actions_path(configured: str | None = None) -> Path:
    """解析注册表文件位置：显式参数优先，其次环境变量，最后按两个候选路径查找。"""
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
    """读取注册表里的全部动作；文件形状非法时直接抛 `ActionsFileError`。"""
    path = resolve_actions_path(configured)
    doc = yaml.safe_load(path.read_text(encoding="utf-8"))
    actions = doc.get("actions") if isinstance(doc, Mapping) else None
    if not isinstance(actions, list) or not actions:
        raise ActionsFileError(f"注册表形状非法（actions 必须是非空列表）：{path}")
    return [dict(item) for item in actions if isinstance(item, Mapping)]


def enabled_action_names(configured: str | None = None) -> frozenset[str]:
    """已启用动作全集：只包含 `enabled=true` 的 `action_id`（注册不等于允许执行）。"""
    return frozenset(str(item.get("action_id")) for item in load_actions(configured)
                     if item.get("enabled") is True and item.get("action_id"))


def draftable_action_names(configured: str | None = None) -> frozenset[str]:
    """可起草动作：enabled 且非只读。

    只读旗标（`flag_*`）没有执行器，按 enabled 下发会让规划师选中一个永远执行不了的动作；
    L3 动作本来就 enabled=false，不在这里重复排除。
    """
    return frozenset(str(item.get("action_id")) for item in load_actions(configured)
                     if item.get("enabled") is True
                     and str(item.get("status") or "") != "readonly"
                     and item.get("action_id"))


def action_status(name: str, configured: str | None = None) -> dict[str, Any] | None:
    """按名取一条动作（供起草拒绝原因使用）；未注册时返回 None。"""
    for item in load_actions(configured):
        if item.get("action_id") == name:
            return item
    return None


def action_param_map(configured: str | None = None) -> dict[str, list[dict[str, Any]]]:
    """返回 `action_id → params_schema.fields` 的映射，供起草侧按契约填 `params`（来源仍是注册表）。

    规划师/分析师必须拿得到参数契约：拿不到就会给空 `params`，命令摘要因此无法重算，预检卡死。
    """
    out: dict[str, list[dict[str, Any]]] = {}
    for item in load_actions(configured):
        name = item.get("action_id")
        if not name:
            continue
        schema = item.get("params_schema")
        fields = schema.get("fields") if isinstance(schema, Mapping) else None
        out[str(name)] = [dict(one) for one in fields] if isinstance(fields, list) else []
    return out


def draft_spec(name: str, configured: str | None = None) -> dict[str, Any] | None:
    """返回起草所需的两个注册表字段：`risk_level`（服务端定档，不采信模型给的档位）+ `preconditions`（计划时快照）。

    白名单即本模块顶部那条规则：`enabled=true` 的 `action_id`。未注册或未启用时返回 None，
    调用方据此不写库，也不给缺失的动作发明默认档位。
    """
    item = action_status(name, configured)
    if item is None or item.get("enabled") is not True:
        return None
    return {"risk_level": int(item.get("risk_level") or 0),
            # 计划行的 `preconditions` 必须是 JSON 对象（键 = 条件名）：
            # 摘要函数 `ops_compute_command_digest` 的 v1 编码要求 field 6 顶层为对象，
            # 传数组会被拒（"params/preconditions 顶层必须是 JSON 对象"）；
            # `OpsRepairPlanController.parseJsonList` 本就支持对象形（`{k:v}` → `[{name,value}]`）。
            # 值 true 表示该条件在计划时已声明。
            "preconditions": {str(one): True for one in item.get("preconditions") or []}}
