# -*- coding: utf-8 -*-
"""AG-P2 诊断规则注册表（数据真源：`document/ops/registry/`）。

对外只暴露加载入口与当前进程注册表单例；模型/解析/派生分别在
`models.py` / `loader.py` / `resolve.py` / `derive.py`。
"""

from __future__ import annotations

from app.ops_registry.loader import (
    DEFAULT_BASELINE_DIR,
    DEFAULT_REGISTRY_RELATIVE,
    LoadedRegistry,
    RegistryLoadError,
    current_registry,
    load_registry,
    load_registry_from_dir,
    register_refresh_hook,
    reset_current_registry,
    resolve_registry_dir,
    set_current_registry,
)

__all__ = [
    "DEFAULT_BASELINE_DIR",
    "DEFAULT_REGISTRY_RELATIVE",
    "LoadedRegistry",
    "RegistryLoadError",
    "current_registry",
    "load_registry",
    "load_registry_from_dir",
    "register_refresh_hook",
    "reset_current_registry",
    "resolve_registry_dir",
    "set_current_registry",
]
