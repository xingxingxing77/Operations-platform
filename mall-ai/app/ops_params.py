# -*- coding: utf-8 -*-
"""动作参数契约校验（人工建计划与诊断 PlanValidator 共用，单一实现）。

只校验契约层（必填/类型/范围/长度/标度）；订单是否存在、状态是否允许等业务事实
留给 portal 写口与 Java 网关。
"""

from __future__ import annotations

from decimal import Decimal, InvalidOperation
from typing import Any, Mapping

from app import ops_actions


def _param_name(field: Mapping[str, Any]) -> str:
    return str(field.get("name") or "").strip()


def _as_decimal(value: Any) -> Decimal | None:
    if isinstance(value, bool) or value is None:
        return None
    try:
        return Decimal(str(value))
    except (InvalidOperation, ValueError):
        return None


def validate_action_params(action: str, params: Mapping[str, Any] | None, *,
                           configured: str | None = None) -> list[str]:
    """按注册表 `params_schema.fields` 校验参数；返回可读错误列表（空 = 通过）。"""
    fields = ops_actions.action_param_map(configured).get(action) or []
    if not fields:
        return [f"动作 {action} 没有可用的参数契约"]
    got = dict(params or {})
    known = {_param_name(f) for f in fields if _param_name(f)}
    unknown = sorted(set(got) - known)
    errors: list[str] = [f"未声明的参数：{name}" for name in unknown]

    for field in fields:
        name = _param_name(field)
        if not name:
            continue
        required = bool(field.get("required"))
        value = got.get(name)
        if value is None or (isinstance(value, str) and value.strip() == ""):
            if required:
                errors.append(f"{name}: 必填")
            continue

        ftype = str(field.get("type") or "")
        if ftype in ("int", "long"):
            if isinstance(value, bool) or not isinstance(value, int):
                errors.append(f"{name}: 必须是整数")
                continue
            lo, hi = field.get("min"), field.get("max")
            if isinstance(lo, (int, float)) and value < lo:
                errors.append(f"{name}: 小于最小值 {lo}")
            if isinstance(hi, (int, float)) and value > hi:
                errors.append(f"{name}: 大于最大值 {hi}")
        elif ftype == "decimal":
            dec = _as_decimal(value)
            if dec is None:
                errors.append(f"{name}: 必须是数字")
                continue
            scale = field.get("scale")
            if isinstance(scale, int) and scale >= 0:
                exponent = dec.as_tuple().exponent
                if isinstance(exponent, int) and -exponent > scale:
                    errors.append(f"{name}: 小数位超过 {scale}")
            lo, hi = _as_decimal(field.get("min")), _as_decimal(field.get("max"))
            if lo is not None and dec < lo:
                errors.append(f"{name}: 小于最小值 {lo}")
            if hi is not None and dec > hi:
                errors.append(f"{name}: 大于最大值 {hi}")
        elif ftype == "string":
            if not isinstance(value, str):
                errors.append(f"{name}: 必须是字符串")
                continue
            limit = field.get("maxLength")
            if isinstance(limit, int) and limit > 0 and len(value) > limit:
                errors.append(f"{name}: 长度超过 {limit}")
        elif ftype == "bool":
            if not isinstance(value, bool):
                errors.append(f"{name}: 必须是布尔值")
        elif ftype == "enum":
            if not isinstance(value, str):
                errors.append(f"{name}: 必须是字符串枚举")
                continue
            values = field.get("values")
            if isinstance(values, list) and values and value not in values:
                errors.append(f"{name}: 不在枚举 {values}")
        else:
            errors.append(f"{name}: 注册表类型 {ftype!r} 不受支持")
    return errors
