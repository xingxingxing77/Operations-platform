"""出站帧脱敏（批70-1 判据③）。

判据③问的是：「名单内字段出现在任一 SSE 帧 ⇒ 断言红」—— 所以这里同时给两件东西：
1. :func:`redact` —— 真干活的那件，递归走 dict/list，把名单键的值换成占位符；
2. :func:`scan_sensitive` —— 判据用的那件，只做**检测**、不做修改（检测与修复分成两个函数，
   免得「检测函数自己顺手改了」把阳性对照做没了）。

名单取的是**凭据类键名**（大小写不敏感、下划线/连字符都算同义），不是"所有看起来敏感的字段"：
过宽会把正常业务字段（如 ``token`` 在优惠券语境）也打码，反而破坏可读性。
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
# `token` 单列：它既是凭据键也是业务词（优惠券/分享 token），所以只在**值像长凭据串**时才打码
_AMBIGUOUS_KEY = "token"


def _norm(key: str) -> str:
    return key.lower().replace("_", "").replace("-", "")


def _looks_like_secret(value: object) -> bool:
    return isinstance(value, str) and len(value) >= 20


def is_sensitive_key(key: str, value: object = None) -> bool:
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
    """返回**仍在泄漏**的位置列表（空列表 = 干净）。只读，不改。

    🔴 「敏感键名」本身不算泄漏 —— 打码后的 ``apiKey: "[已脱敏]"`` 键名还在、值已经没了。
    所以判定是「键敏感 **且** 值不是占位符」，否则脱敏后的载荷会被自己的检测器判成脏的。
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
