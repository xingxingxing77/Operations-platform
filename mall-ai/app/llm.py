"""云端 LLM 的流式封装。

两条协议通路，由配置键 `mall.ai.llm.protocol` 选路（缺省 openai，存量配置零改动）：

- **openai**（缺省）：`chat.completions` 形。只使用已经实际验证过可用的接口形态。厂商文档里
  另有 `POST https://api.stepfun.com/v1/responses`，但该端点尚未实测；在完成验证之前，
  不照文档单方面切换过去。
- **anthropic**：Anthropic 兼容端点（Volcano Ark `…/api/coding` 等）的 `/v1/messages` 流式形。
  与 openai 通路的三处协议形状差异都在本模块内抹平、调用方无感：系统提示词要挪到顶层
  `system` 字段；usage 映射回 prompt/completion/total_tokens 三键；截断原因映射回
  finish_reason（`max_tokens` → `length`，text2sql 的"加预算重发"分流靠这个值）。

客户端在启动期创建一次、挂在 `app.state` 上，请求内不再现建现关。

🔴 2026-12-11 用户令：当前通道 = **OpenCode Go (Chat)** `https://opencode.ai/zen/go/v1` /
`deepseek-v4.1-flash`（旧 StepFun/ARK 作废）。该网关要求每个请求带 `x-opencode-session`，
缺了回 400 `MissingSessionID`；`LlmStream.__init__` 在目标含 `opencode.ai` 时自动生成，
也可用 `MALL_AI_LLM_SESSION_ID` 固定会话号。
"""

from __future__ import annotations

import json
import os
import uuid
from collections.abc import AsyncIterator, Sequence
from contextvars import ContextVar

from openai import AsyncOpenAI
import httpx
from httpx import AsyncClient, Timeout

from app.config import Settings

# 一轮对话的最长等待：连接 3 s 内建不起来就是部署问题，别挂着；首 token 之后的停顿按 60 s 算
DEFAULT_TIMEOUT = Timeout(60.0, connect=3.0)

# Anthropic 兼容端点的协议版本请求头，与另一项目已跑通的 Ark 形状一致。
ANTHROPIC_VERSION = "2023-06-01"
# Anthropic 协议下 max_tokens 是必填项，不能像 openai 通路那样省略字段。调用方没给时补这枚
# 天花板而不是模型能力上限：同 insight 限额的理由，没配也必须有一道，防单请求失控账单。
ANTHROPIC_DEFAULT_MAX_TOKENS = 4096
# stop_reason → finish_reason 映射；表外值原样透传（宁可透传生词也不静默吞掉新形态）。
_STOP_REASON_TO_FINISH = {"end_turn": "stop", "stop_sequence": "stop", "max_tokens": "length"}


class LlmStream:
    """云端模型的流式调用封装：逐段产出回答文本，并记录本次调用的 usage 与
    `finish_reason` 供成本分摊和失败分流使用。全进程共用一枚实例，观测值按任务隔离。"""

    def __init__(self, settings: Settings, timeout: Timeout = DEFAULT_TIMEOUT,
                 max_retries: int | None = None, http_client: AsyncClient | None = None,
                 disable_thinking: bool = False, extra_body: dict | None = None,
                 temperature: float | None = None, protocol: str | None = None) -> None:
        """`max_retries` = 这一枚客户端自己的重试策略（**只作用于 openai 通路**：
        anthropic 通路是裸 httpx 流，无自动重试，429/5xx 直接抛异常走调用方的降级路径）：

        - `None`（默认）：吃 SDK 默认（max_retries=2）。一次被 429 挡下的请求会在
          StepFun 侧重试两轮，限额计数与账单按 3 次算。面向用户的流式对话应该这样：
          一遇 429 就重试，比直接断给用户看更好。
        - `0`：快失败。一次 429 就判定失败，立刻走各自的降级路径（仍是 200 + 降级标记）。
          给可缺省的旁路生成（洞察 / 评价分析 / L2 精排）用——它们慢一拍或不成功都不伤主流程，
          而重试会把等待转嫁给用户，还让限流计数与账单读数失真。

        `http_client` 只为单元测试留的接缝：不传就由 SDK 自建连接池，生产路径不变。
        anthropic 通路复用同一个接缝注入 `httpx` 客户端。

        `disable_thinking` = 关掉思考型模型的内部推理（vLLM 系 `chat_template_kwargs.enable_thinking`）。
        🔴 2026-10-26 直连探针 + 三轮真机冒烟现证：step-3.5-flash 的推理 token 计入
        completion（也吃 max_tokens 预算），诊断图的 JSON 输出契约下 4 发里 3 发被推理
        耗尽 1200 上限（finish=length、content 空/截断，协调器这种 ≤200 token 的小任务也一样）；
        `enable_thinking=false` 把推理压到几百字符后正文完整（completion 1200→467）。
        只给**结构化 JSON 输出**的调用开（诊断臂 llm_no_retry）；C 端聊天质量优先，保持默认 False。
        ⚠️ 仅 openai 通路生效；anthropic 通路需要关思考时用 `extra_body` 传供应商自己的键。

        `temperature` = 采样温度；`None` 表示不发送该参数（沿用供应商默认）。评测要求
        同配置可重复时显式传 0（2026-11-02 现证：同单图臂同配置两枪 9/16 vs 7/16，
        未固定温度 ⇒ 跨枪读数不可比）。

        `protocol` = 协议选路（openai | anthropic）；缺省读配置 `mall.ai.llm.protocol`，
        显式参数优先于配置——评测工装常在程序内覆盖而不动 Nacos。值非法当场报错，
        不静默回退：发错形状的请求在运行期只会表现为难排查的 4xx。
        """
        self._model = settings.llm_model
        extra: dict = {"http_client": http_client} if http_client is not None else {}
        if max_retries is not None:
            extra["max_retries"] = max_retries
        # OpenCode Go 网关要求每个请求带 x-opencode-session（缺了回 400 MissingSessionID）。
        # 只在目标是 opencode.ai、或显式设置了 MALL_AI_LLM_SESSION_ID 时附加，其它通道零变化。
        session_id = os.environ.get("MALL_AI_LLM_SESSION_ID", "").strip()
        if not session_id and "opencode.ai" in settings.llm_base_url:
            session_id = f"mall-ai-{uuid.uuid4().hex}"
        if session_id:
            extra["default_headers"] = {"x-opencode-session": session_id}
        # openai 3.19 起客户端改用 httpx2：它只认 float / tuple / httpx2.Timeout，
        # 传入 httpx.Timeout 在 httpx2 2.18+ 会抛 TypeError（CI 首次运行现证）。
        # openai 通路把 httpx.Timeout 折算成 (connect, read, write, pool) 四元组，
        # anthropic 通路仍走 httpx 的 AsyncClient，保留原 Timeout。
        sdk_timeout = ((timeout.connect, timeout.read, timeout.write, timeout.pool)
                       if isinstance(timeout, httpx.Timeout) else timeout)
        self._client = AsyncOpenAI(base_url=settings.llm_base_url, api_key=settings.llm_api_key,
                                   timeout=sdk_timeout, **extra)
        self._protocol = (protocol or settings.llm_protocol or "openai").strip().lower()
        if self._protocol not in ("openai", "anthropic"):
            raise ValueError(f"未知 LLM 协议：{self._protocol!r}（只认 openai/anthropic）")
        if self._protocol == "anthropic":
            # anthropic 通路不走 openai SDK，直接 httpx；base_url 必须带上——请求里用的是
            # 相对路径 /v1/messages，没有 base_url 连 URL 都拼不出来。密钥只进请求头，
            # ⛔ 不进日志与异常消息。
            self._anthropic_key = settings.llm_api_key
            self._anthropic_http = http_client or AsyncClient(base_url=settings.llm_base_url,
                                                              timeout=timeout)
        self._disable_thinking = disable_thinking
        self._extra_body = extra_body
        self._temperature = temperature
        self.max_retries = max_retries       # 只读回显：装配处和测试直接读这个属性，不从 SDK 内部挖值
        # 成本分账的原料：StepFun 在最后一个流式块里带 usage，这里顺手接住。
        # 存放位置必须是每实例一个 ContextVar，而不是普通实例字段：同一枚实例会被并发请求
        # 共用（insight / 评价分析等旁路生成共用同一枚 llm_no_retry），普通字段下两条流互相
        # 覆盖，usage 会记到别人头上（串账）。ContextVar 按任务隔离，各请求读到自己那份。
        self._usage_var: ContextVar[dict | None] = ContextVar(f"llm_last_usage_{id(self)}", default=None)
        # 同理的第二个观测位：本次调用的 `finish_reason`（"length" = 被 max_tokens 截断，
        # 正文为空的推理耗尽就是这个形状）。同样用 ContextVar 而不是普通实例字段，防并发串账。
        self._finish_var: ContextVar[str | None] = ContextVar(f"llm_last_finish_reason_{id(self)}", default=None)

    @property
    def last_usage(self) -> dict | None:
        """当前任务最近一次调用的 usage；调用尚未完成或服务端没返回时为 `None`。"""
        return self._usage_var.get()

    @last_usage.setter
    def last_usage(self, value: dict | None) -> None:
        """写入点：由流内部按任务写。保留 setter 是为了让测试替身与生产同形
        （`tests/conftest.py` 的 `install_llm` 用 `self.last_usage = usage` 喂值）。"""
        self._usage_var.set(value)

    @property
    def last_finish_reason(self) -> str | None:
        """当前任务最近一次调用的 `finish_reason`；流未完成或服务端没返回时为 `None`。

        消费方（`app/text2sql.plan()` 的失败分流）用它把"空正文"分成两类：
        "length" 说明输出预算被模型内部推理耗尽，应加大预算重发；
        其他值（如 "stop"）说明模型正常返回了空内容，原样重发即可。
        """
        return self._finish_var.get()

    @last_finish_reason.setter
    def last_finish_reason(self, value: str | None) -> None:
        self._finish_var.set(value)

    async def stream_text(self, messages: Sequence[dict[str, str]],
                          max_tokens: int | None = None) -> AsyncIterator[str]:
        """`max_tokens` 是单次调用的成本上限：思考型模型会在内部迭代里自行堆 token，
        不封顶时一条很短的输入也可能产生离谱账单。对思考型模型它还有另一半含义：
        上限设得太小会被推理过程耗尽，此时静默返回空 content，而不是报错。

        只 yield `delta.content`：StepFun 的思考内容走单独的 `delta.reasoning_content`
        （同一条流里两者并存），按契约不对 C 端外露。anthropic 通路下系统提示词会在
        `_stream_anthropic` 里挪到顶层 `system` 字段，调用方仍按 openai 形传 messages。
        """
        self.last_usage = None                       # 不残留上一次调用的值，避免两次花费记到一条头上
        self.last_finish_reason = None               # 同理不残留上次的截断标记，防止误触"加预算重发"分支
        if self._protocol == "anthropic":
            async for piece in self._stream_anthropic(messages, max_tokens):
                yield piece
            return
        kwargs = {'max_tokens': max_tokens} if max_tokens else {}
        if self._temperature is not None:
            kwargs['temperature'] = self._temperature
        if self._disable_thinking:
            # 经 SDK 的 extra_body 并入请求体（非 SDK 类型化参数）；见构造函数里的现证注释
            kwargs['extra_body'] = {'chat_template_kwargs': {'enable_thinking': False}}
        if self._extra_body is not None:
            # 供应商专用开关（如 OpenRouter 的 {"reasoning": {"enabled": true}}）；
            # 显式传入时覆盖 disable_thinking 的 StepFun 形 extra_body。
            kwargs['extra_body'] = self._extra_body
        stream = await self._client.chat.completions.create(model=self._model, messages=list(messages),
                                                            stream=True, **kwargs)
        try:
            async for chunk in stream:
                usage = getattr(chunk, "usage", None)
                if usage is not None:
                    self.last_usage = _as_dict(usage)
                choices = getattr(chunk, "choices", None)
                if not choices:
                    continue
                finish = getattr(choices[0], "finish_reason", None)
                if finish:
                    self.last_finish_reason = finish
                piece = getattr(choices[0].delta, "content", None)
                if piece:
                    yield piece
        finally:
            await stream.close()


    async def _stream_anthropic(self, messages: Sequence[dict[str, str]],
                                max_tokens: int | None) -> AsyncIterator[str]:
        """Anthropic 兼容通路的流式实现：`POST {base}/v1/messages` + SSE 事件流。

        与 openai 通路的三处形状差异都在这里抹平、调用方无感：系统提示词挪到顶层
        `system` 字段（该协议的 messages 不收 system 角色）；usage 映射回
        prompt/completion/total_tokens 三键（成本记账按 openai 形的键读）；stop_reason
        映射回 finish_reason（见 `_STOP_REASON_TO_FINISH`）。无 SDK 自动重试——
        429/5xx 原样抛给调用方的降级路径，重试会让限流计数与账单读数失真（同上面
        `max_retries=0` 档的理由）。⛔ 异常消息里不带密钥。
        """
        system_parts = [str(m.get("content") or "") for m in messages if m.get("role") == "system"]
        body: dict = {
            "model": self._model,
            "max_tokens": max_tokens if max_tokens else ANTHROPIC_DEFAULT_MAX_TOKENS,
            "stream": True,
            "messages": [{"role": m["role"], "content": m["content"]}
                         for m in messages if m.get("role") != "system"],
        }
        if system_parts:
            body["system"] = "\n\n".join(system_parts)
        if self._temperature is not None:
            body["temperature"] = self._temperature
        if self._extra_body is not None:
            # 供应商专用开关的统一出口：显式传入时并入请求体（Anthropic 形的键由调用方负责，
            # 与 openai 通路"显式传入覆盖 disable_thinking"是同一条规则）。
            body.update(self._extra_body)
        headers = {"x-api-key": self._anthropic_key, "anthropic-version": ANTHROPIC_VERSION}
        usage: dict = {}
        async with self._anthropic_http.stream("POST", "/v1/messages",
                                               headers=headers, json=body) as resp:
            if resp.status_code != 200:
                detail = (await resp.aread()).decode("utf-8", errors="replace")
                raise RuntimeError(f"Anthropic 通路 HTTP {resp.status_code}：{detail[:500]}")
            # SSE 事件按行到：只解析 `data:` 行（`event:` 行与 data.type 重复，ping/注释行直接略过）。
            async for line in resp.aiter_lines():
                if not line.startswith("data:"):
                    continue
                event = json.loads(line[len("data:"):].strip())
                etype = event.get("type")
                if etype == "message_start":
                    usage["prompt_tokens"] = int((event.get("message") or {}).get("usage", {})
                                                 .get("input_tokens") or 0)
                elif etype == "content_block_delta":
                    piece = (event.get("delta") or {}).get("text")
                    if piece:
                        yield piece
                elif etype == "message_delta":
                    stop = (event.get("delta") or {}).get("stop_reason")
                    if stop:
                        self.last_finish_reason = _STOP_REASON_TO_FINISH.get(stop, stop)
                    usage_ev = event.get("usage") or {}
                    out = usage_ev.get("output_tokens")
                    if out is not None:
                        usage["completion_tokens"] = int(out)
                    # 🔴 2026-11-08 Ark 真端点探针现证：message_start 的 input_tokens 是占位 0，
                    # 真值在 message_delta.usage 里——非零时覆盖，否则成本记账漏算整个输入侧。
                    inp = usage_ev.get("input_tokens")
                    if inp is not None and int(inp) > 0:
                        usage["prompt_tokens"] = int(inp)
                elif etype == "error":
                    raise RuntimeError(f"Anthropic 通路流内错误：{event}")
        if usage:
            usage.setdefault("completion_tokens", 0)
            usage["total_tokens"] = usage.get("prompt_tokens", 0) + usage.get("completion_tokens", 0)
            self.last_usage = usage


def _as_dict(usage: object) -> dict:
    if hasattr(usage, 'model_dump'):
        return {k: v for k, v in usage.model_dump().items() if v is not None and k != 'completion_tokens_details'}
    return dict(usage)  # type: ignore[arg-type]
