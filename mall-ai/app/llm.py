"""云端 LLM（StepFun）的流式封装。

只使用已经实际验证过可用的 `chat.completions` 接口形态。厂商文档里另有
`POST https://api.stepfun.com/v1/responses`，但该端点尚未实测；在完成验证之前，
不照文档单方面切换过去。

客户端在启动期创建一次、挂在 `app.state` 上，请求内不再现建现关。
"""

from __future__ import annotations

from collections.abc import AsyncIterator, Sequence
from contextvars import ContextVar

from openai import AsyncOpenAI
from httpx import AsyncClient, Timeout

from app.config import Settings

# 一轮对话的最长等待：连接 3 s 内建不起来就是部署问题，别挂着；首 token 之后的停顿按 60 s 算
DEFAULT_TIMEOUT = Timeout(60.0, connect=3.0)


class LlmStream:
    """云端模型的流式调用封装：逐段产出回答文本，并记录本次调用的 usage 与
    `finish_reason` 供成本分摊和失败分流使用。全进程共用一枚实例，观测值按任务隔离。"""

    def __init__(self, settings: Settings, timeout: Timeout = DEFAULT_TIMEOUT,
                 max_retries: int | None = None, http_client: AsyncClient | None = None,
                 disable_thinking: bool = False, extra_body: dict | None = None,
                 temperature: float | None = None) -> None:
        """`max_retries` = 这一枚客户端自己的重试策略：

        - `None`（默认）：吃 SDK 默认（max_retries=2）。一次被 429 挡下的请求会在
          StepFun 侧重试两轮，限额计数与账单按 3 次算。面向用户的流式对话应该这样：
          一遇 429 就重试，比直接断给用户看更好。
        - `0`：快失败。一次 429 就判定失败，立刻走各自的降级路径（仍是 200 + 降级标记）。
          给可缺省的旁路生成（洞察 / 评价分析 / L2 精排）用——它们慢一拍或不成功都不伤主流程，
          而重试会把等待转嫁给用户，还让限流计数与账单读数失真。

        `http_client` 只为单元测试留的接缝：不传就由 SDK 自建连接池，生产路径不变。

        `disable_thinking` = 关掉思考型模型的内部推理（vLLM 系 `chat_template_kwargs.enable_thinking`）。
        🔴 2026-10-26 直连探针 + 三轮真机冒烟现证：step-3.5-flash 的推理 token 计入
        completion（也吃 max_tokens 预算），诊断图的 JSON 输出契约下 4 发里 3 发被推理
        耗尽 1200 上限（finish=length、content 空/截断，协调器这种 ≤200 token 的小任务也一样）；
        `enable_thinking=false` 把推理压到几百字符后正文完整（completion 1200→467）。
        只给**结构化 JSON 输出**的调用开（诊断臂 llm_no_retry）；C 端聊天质量优先，保持默认 False。

        `temperature` = 采样温度；`None` 表示不发送该参数（沿用供应商默认）。评测要求
        同配置可重复时显式传 0（2026-11-02 现证：同单图臂同配置两枪 9/16 vs 7/16，
        未固定温度 ⇒ 跨枪读数不可比）。
        """
        self._model = settings.llm_model
        extra: dict = {"http_client": http_client} if http_client is not None else {}
        if max_retries is not None:
            extra["max_retries"] = max_retries
        self._client = AsyncOpenAI(base_url=settings.llm_base_url, api_key=settings.llm_api_key,
                                   timeout=timeout, **extra)
        self._disable_thinking = disable_thinking
        self._extra_body = extra_body
        self._temperature = temperature
        self.max_retries = max_retries       # 只读回显：装配处和测试直接读这个属性，不从 SDK 内部挖值
        # 成本分账的原料：StepFun 在最后一个流式块里带 usage，这里顺手接住。
        # 存放位置必须是每实例一个 ContextVar，而不是普通实例字段：同一枚实例会被并发请求
        # 共用（app.state.llm 全进程只有一枚），普通字段下两条流互相覆盖，usage 会记到别人
        # 头上（串账）。ContextVar 按任务隔离，各请求读到自己那份；读点（cost/rerank_l2/main）不用改。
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
        （同一条流里两者并存），按契约不对 C 端外露。
        """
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
        self.last_usage = None                       # 不残留上一次调用的值，避免两次花费记到一条头上
        self.last_finish_reason = None               # 同理不残留上次的截断标记，防止误触"加预算重发"分支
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


def _as_dict(usage: object) -> dict:
    if hasattr(usage, 'model_dump'):
        return {k: v for k, v in usage.model_dump().items() if v is not None and k != 'completion_tokens_details'}
    return dict(usage)  # type: ignore[arg-type]
