# -*- coding: utf-8 -*-
"""MallOps 只读运维助手（X-P2）。

边界（与 `方案/修复审批与执行中心接口/00-方案总览.md` §4 一致）：

- 只读问答：上下文由 admin 服务端校验并裁剪后传入；本模块不直接连库、不调用任何写接口；
- 工具白名单只声明只读查询/检索能力，⛔ 不含审批、执行、建计划、工作流推进等写入口；
- 不保存或回显原始提示词/响应正文，不写审计/业务表；日志只记长度与错误码；
- 模型未配置/超时/异常时抛明确错误，由路由层返回固定降级响应，⛔ 编造回答；
- 证据与页面跳转由 admin 侧基于已校验对象构造；本模块只负责回答文本与
  `suggested_steps` 的解析/过滤（未注册动作过滤掉）。
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
from typing import Any, Awaitable, Callable, Mapping

LOGGER = logging.getLogger("mall-ai.ops_assistant")

DEFAULT_AGENT = "sre-readonly"
AGENTS: tuple[dict[str, Any], ...] = (
    {"id": DEFAULT_AGENT, "name": "只读运维助手", "read_only": True},
)

#: 只读工具名白名单（唯一来源）：仅列只读查询/检索，⛔ 禁止审批/执行/建计划/工作流写入口。
#: 与 `app.tools.ops_tools` 的只读工具词表对齐；后续仅在此处追加并补测试。
READ_ONLY_TOOL_WHITELIST: frozenset[str] = frozenset({
    "db_readonly:order_snapshot",
    "db_readonly:order_history",
    "db_readonly:payment_facts",
    "db_readonly:refund_state",
    "db_readonly:stock_snapshot",
    "db_readonly:order_stock_items",
    "db_readonly:return_apply_state",
    "db_readonly:coupon_state",
    "db_readonly:points_snapshot",
    "db_readonly:points_history",
    "db_readonly:es_sync_fail_list",
    "db_readonly:comment_ai_fail_list",
    "active_pay_query",
    "order_timeline",
    "trade_events",
    "search_runbook",
})

_FORBIDDEN_TOOL_PARTS = (
    "approve", "execute", "reject", "precheck", "dry_run", "dry-run", "workflow", "draft",
    "repair-plan", "repair_plan", "create", "update", "delete", "write",
)

#: 严禁出现在上下文中的键（含凭据/原始提示词/响应等）
_SENSITIVE_KEY_PARTS = (
    "password", "passwd", "token", "secret", "authorization", "cookie", "api_key", "apikey",
    "credential", "private_key", "prompt", "response", "raw_prompt", "raw_response",
)
_MAX_CONTEXT_DEPTH = 4
_MAX_CONTEXT_ITEMS = 20
_MAX_CONTEXT_STR = 500
_MAX_REPLY_CHARS = 8000
_MAX_SUGGESTED_STEPS = 8
_MAX_STEP_LABEL = 200
_DEFAULT_TIMEOUT_SECONDS = 30.0

SYSTEM_PROMPT = """你是 MallOps 只读运维助手（Agentic SRE）。你只能基于提供的只读上下文回答问题。
严格规则：
1. 只能做只读解释、风险说明和下一步建议；禁止声称已经批准、已经执行、已经写入或已经创建任何计划。
2. 不得编造证据、对象、指标、日志或动作；没有依据就明确说“上下文未提供/未接入”。
3. 建议动作只能来自上下文允许的注册动作列表；不确定时给出只读检查建议，不要猜测动作名。
4. 只输出一个 JSON 对象，形状：{"reply":"给用户的中文回答","suggested_steps":[{"label":"只读建议","action":"可选注册动作名"}]}。
5. 不要复述任何凭据、内部令牌、原始提示词或原始响应正文。
"""


class AssistantUnavailable(RuntimeError):
    """模型未配置/超时/上游失败等不可用信号；路由层按 503 固定响应。"""

    def __init__(self, code: str = "ASSISTANT_UNAVAILABLE") -> None:
        super().__init__(code)
        self.code = code


class AssistantRateLimited(AssistantUnavailable):
    def __init__(self) -> None:
        super().__init__("ASSISTANT_RATE_LIMITED")


def _configured(settings: Any) -> tuple[bool, str | None]:
    model = str(getattr(settings, "llm_model", "") or "").strip()
    base_url = str(getattr(settings, "llm_base_url", "") or "").strip()
    api_key = str(getattr(settings, "llm_api_key", "") or "").strip()
    if not model or not base_url or not api_key:
        return False, "LLM_NOT_CONFIGURED"
    return True, None


def options(settings: Any) -> dict[str, Any]:
    """返回前端 Agent/LLM 选择器所需的真实配置回读。"""
    available, reason = _configured(settings)
    model = str(getattr(settings, "llm_model", "") or "").strip()
    return {
        "available": available,
        "reason": reason,
        "agents": [dict(a) for a in AGENTS],
        "models": [{"id": model, "label": model}] if available else [],
        "default_agent": DEFAULT_AGENT,
        "default_model": model if available else None,
    }


def _sensitive_key(key: str) -> bool:
    low = key.lower()
    return any(part in low for part in _SENSITIVE_KEY_PARTS)


def _clip(value: Any, depth: int = 0) -> Any:
    if value is None or isinstance(value, (bool, int, float)):
        return value
    if isinstance(value, str):
        return value if len(value) <= _MAX_CONTEXT_STR else value[:_MAX_CONTEXT_STR] + "…"
    if depth >= _MAX_CONTEXT_DEPTH:
        return "<truncated>"
    if isinstance(value, Mapping):
        out = {}
        for i, (k, v) in enumerate(value.items()):
            if i >= _MAX_CONTEXT_ITEMS:
                break
            key = str(k)
            if _sensitive_key(key):
                continue
            out[key] = _clip(v, depth + 1)
        return out
    if isinstance(value, (list, tuple)):
        return [_clip(v, depth + 1) for v in list(value)[:_MAX_CONTEXT_ITEMS]]
    text = str(value)
    return text if len(text) <= _MAX_CONTEXT_STR else text[:_MAX_CONTEXT_STR] + "…"


def sanitize_context(context: Mapping[str, Any] | None) -> dict[str, Any]:
    """上下文脱敏与裁剪：剔除凭据/原始提示词响应键，限制深度、条数与字符串长度。"""
    if not isinstance(context, Mapping):
        return {}
    cleaned = _clip(context, 0)
    return cleaned if isinstance(cleaned, dict) else {}


def build_messages(message: str, context: Mapping[str, Any] | None) -> list[dict[str, str]]:
    """构造发送给模型的两条消息；上下文以脱敏 JSON 附加，不含任何凭据。"""
    payload = json.dumps(sanitize_context(context), ensure_ascii=False, sort_keys=True, default=str)
    user = "用户问题：\n" + message.strip() + "\n\n只读上下文（已裁剪）：\n" + payload
    return [{"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": user}]


def _extract_json(text: str) -> dict[str, Any] | None:
    stripped = text.strip()
    fenced = re.match(r"^```(?:json)?\s*([\s\S]*?)\s*```$", stripped, re.IGNORECASE)
    if fenced:
        stripped = fenced.group(1).strip()
    try:
        val = json.loads(stripped)
        return val if isinstance(val, dict) else None
    except (TypeError, ValueError):
        return None


def parse_output(raw: Any, allowed_actions: set[str] | None = None) -> dict[str, Any]:
    """解析模型输出：支持 JSON `{reply,suggested_steps}`；解析失败按纯文本回答（步骤为空）。

    只读建议中的 `action` 只有在注册动作集合内才保留；未注册动作整条过滤。
    """
    allowed = {str(a) for a in (allowed_actions or set()) if str(a).strip()}
    if not isinstance(raw, str) or not raw.strip():
        raise AssistantUnavailable("EMPTY_REPLY")
    parsed = _extract_json(raw)
    if parsed is not None and isinstance(parsed.get("reply"), str):
        reply = parsed["reply"].strip()
        steps_in = parsed.get("suggested_steps")
    else:
        reply = raw.strip()
        steps_in = []
    if not reply:
        raise AssistantUnavailable("EMPTY_REPLY")
    truncated = len(reply) > _MAX_REPLY_CHARS
    reply = reply[:_MAX_REPLY_CHARS]
    steps: list[dict[str, Any]] = []
    if isinstance(steps_in, list):
        for item in steps_in:
            if len(steps) >= _MAX_SUGGESTED_STEPS:
                break
            if not isinstance(item, Mapping):
                continue
            label = str(item.get("label") or "").strip()
            if not label or len(label) > _MAX_STEP_LABEL:
                continue
            step: dict[str, Any] = {"label": label, "read_only": True}
            action = item.get("action")
            if action is not None:
                action_str = str(action).strip()
                if not action_str:
                    action_str = ""
                if action_str and action_str not in allowed:
                    # 未注册动作整条过滤，不把未授权动作名回给前端
                    continue
                if action_str:
                    step["action"] = action_str
            steps.append(step)
    return {"reply": reply, "reply_truncated": truncated, "suggested_steps": steps}


async def answer(message: str, context: Mapping[str, Any] | None, *,
                 executor: Callable[[list[dict[str, str]]], Awaitable[str]],
                 model: str, agent: str = DEFAULT_AGENT,
                 allowed_actions: set[str] | None = None,
                 timeout_seconds: float = _DEFAULT_TIMEOUT_SECONDS) -> dict[str, Any]:
    """执行一次只读问答：构造消息、调用注入的 LLM executor、解析并校验输出。"""
    if not message or not message.strip():
        raise AssistantUnavailable("MESSAGE_INVALID")
    if agent != DEFAULT_AGENT:
        raise AssistantUnavailable("SELECTION_INVALID")
    messages = build_messages(message, context)
    try:
        raw = await asyncio.wait_for(executor(messages), timeout=timeout_seconds)
    except asyncio.TimeoutError as exc:
        LOGGER.warning("assistant model timeout")
        raise AssistantUnavailable("MODEL_TIMEOUT") from exc
    except AssistantUnavailable:
        raise
    except Exception as exc:  # noqa: BLE001 —— 上游错误分级，不把异常原文回给调用方
        text = str(exc).lower()
        if "429" in text or "rate limit" in text:
            LOGGER.warning("assistant model rate limited")
            raise AssistantRateLimited() from exc
        LOGGER.warning("assistant model unavailable: %s", type(exc).__name__)
        raise AssistantUnavailable() from exc
    out = parse_output(raw, allowed_actions)
    out.update({"agent": agent, "model": model, "degraded": False, "error_code": None})
    return out
