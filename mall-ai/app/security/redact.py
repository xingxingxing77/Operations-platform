"""出站 SSE 帧的脱敏工具。

这里同时提供两个职责分开的函数：
1. :func:`redact` —— 实际做脱敏的那个，递归遍历 dict/list，把名单内键的值替换成占位符；
2. :func:`scan_sensitive` —— 只做检测、不做修改，返回仍然含敏感值的位置，供调用方断言响应没有泄漏。
   检测和修改分成两个函数，是为了避免检测函数顺手改了数据，让"改动前确实有泄漏"这一步没法验证。

名单只收录凭据类键名（大小写不敏感，下划线与连字符视为同义），不是所有看起来敏感的字段：
范围过宽会把正常业务字段（例如优惠券语境里的 ``token``）也打码，反而破坏可读性。
"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from typing import Any

PLACEHOLDER = "[已脱敏]"

# 归一化后比对：小写、去掉 `_` 与 `-`
_SENSITIVE_KEYS = (
    "apikey",
    "internaltoken",
    "secret",
    "password",
    "passwd",
    "authorization",
    "accesstoken",
    "refreshtoken",
    "jwtsecret",
)
# token 单独处理：它既可能是凭据键，也可能是业务词（优惠券/分享 token），所以只在值像长凭据串时才打码
_AMBIGUOUS_KEY = "token"


def _norm(key: str) -> str:
    return key.lower().replace("_", "").replace("-", "")


def _looks_like_secret(value: object) -> bool:
    return isinstance(value, str) and len(value) >= 20


def is_sensitive_key(key: str, value: object = None) -> bool:
    """判断某个键是否需要脱敏：名单内的键直接命中，`token` 只在值像长凭据串时才命中。"""
    norm = _norm(key)
    if norm in _SENSITIVE_KEYS:
        return True
    return norm == _AMBIGUOUS_KEY and _looks_like_secret(value)


def redact(obj: Any) -> Any:
    """递归复制并打码；原对象不动（调用方常把同一份 dict 复用到多处）。"""
    if isinstance(obj, Mapping):
        out: dict[Any, Any] = {}
        for k, v in obj.items():
            if isinstance(k, str) and is_sensitive_key(k, v):
                out[k] = PLACEHOLDER
            else:
                out[k] = redact(v)
        return out
    if isinstance(obj, Sequence) and not isinstance(obj, (str, bytes, bytearray)):
        return [redact(v) for v in obj]
    return obj


def scan_sensitive(obj: Any, path: str = "$") -> list[str]:
    """返回仍然包含敏感值的位置列表，空列表表示干净。只读，不修改传入的对象。

    敏感键名本身不算泄漏：打码后的 ``apiKey: "[已脱敏]"`` 键名还在，只是值没了。
    所以判定条件是「键敏感 且 值不等于占位符」，否则脱敏后的载荷会被自己的检测器判成脏的。
    """
    hits: list[str] = []
    if isinstance(obj, Mapping):
        for k, v in obj.items():
            here = f"{path}.{k}"
            if isinstance(k, str) and v != PLACEHOLDER and is_sensitive_key(k, v):
                hits.append(here)
            hits.extend(scan_sensitive(v, here))
    elif isinstance(obj, Sequence) and not isinstance(obj, (str, bytes, bytearray)):
        for i, v in enumerate(obj):
            hits.extend(scan_sensitive(v, f"{path}[{i}]"))
    return hits
