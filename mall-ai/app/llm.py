"""云端 LLM 的流式封装（批66-1）。

🔴 只用 `chat.completions` 这条已确证可用的形状。§6.5 定稿里写的
`POST https://api.stepfun.com/v1/responses` **还没实测**（那是 A1 探针④，花钱那两道之一），
「不许照文档假设写码」这条纪律在这里生效：探针④出读数之前不切端点。

客户端在启动期建一次、挂在 `app.state` 上，请求内不再现建现关。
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
    def __init__(self, settings: Settings, timeout: Timeout = DEFAULT_TIMEOUT,
                 max_retries: int | None = None, http_client: AsyncClient | None = None) -> None:
        """`max_retries` = **这一枚客户端自己的重试策略**（D75 裁决一）：

        - `None`（默认）⇒ 吃 SDK 默认（`max_retries=2` ⇒ 一次用户可见的 429 在 StepFun 侧**算 3 发**）。
          ⛔ 这是**用户盯屏的流式**该有的行为：一遇 429 就断给用户看，比多打两枪更坏。
        - `0` ⇒ **快失败**：一次 429 就是一发，立刻走各自的降级（200 + fallback）。
          给「可缺省的旁路生成」（洞察 / 评价分析 / L2 精排）用 —— 它们慢一拍不会伤到谁，
          但把重试次数转嫁给用户等待时间、还让限流计数与账单读数是失真的（`plan/08` 那发 429 实测算了 3 次）。

        `http_client` 只为**单测**留的接缝：不传就由 SDK 自己建连接池（生产路径一字不变）。
        """
        self._model = settings.llm_model
        extra: dict = {"http_client": http_client} if http_client is not None else {}
        if max_retries is not None:
            extra["max_retries"] = max_retries
        self._client = AsyncOpenAI(base_url=settings.llm_base_url, api_key=settings.llm_api_key,
                                   timeout=timeout, **extra)
        self.max_retries = max_retries       # 只读回显（装配处与判据读它，⛔ 不从 SDK 内部挖）
        # 成本分账（M7 验收项）的原料：StepFun 在**最后一个流式块**里带 usage（探针 p10 现证），
        # 这里顺手接住。🔴 存放位置是**每实例一个 ContextVar**，⛔ 不是普通实例字段：同一枚实例被
        # 并发请求共用（`app.state.llm` 全进程一枚）时，普通字段下两条流互相覆盖 ⇒ usage 记到别人头上
        # （串账）。ContextVar 按任务隔离 ⇒ 各自读到自己那一发；读点（cost/rerank_l2/main）一行不改（批116 修）。
        self._usage_var: ContextVar[dict | None] = ContextVar(f"llm_last_usage_{id(self)}", default=None)
        # 同族同理由的第二个观测位（批314·TB3）：这一发的 `finish_reason`（`"length"` = 被 `max_tokens`
        # 截断——TB1 现证 1200 档的空正文就是这个形状）。⛔ 同样**不用普通实例字段**：并发流会串账。
        self._finish_var: ContextVar[str | None] = ContextVar(f"llm_last_finish_reason_{id(self)}", default=None)

    @property
    def last_usage(self) -> dict | None:
        """最近一发（**本任务**）的 usage；这一发还没走完 / 服务端没回 ⇒ `None`。"""
        return self._usage_var.get()

    @last_usage.setter
    def last_usage(self, value: dict | None) -> None:
        """写点：流内部按任务写。留 setter 是为了让"模拟流式块"的替身与生产同形
        （`tests/conftest.py` 的 `install_llm` 用 `self.last_usage = usage` 喂 usage）。"""
        self._usage_var.set(value)

    @property
    def last_finish_reason(self) -> str | None:
        """最近一发（**本任务**）的 `finish_reason`；流没走完 / 服务端没回 ⇒ `None`。

        消费方（`app/text2sql.plan()` 的失败分流）用它把"空正文"分成两类：
        `"length"` = 预算被推理吃光（A 类，该加预算重发）；其余（如 `"stop"`）= B 类（原样再发）。
        """
        return self._finish_var.get()

    @last_finish_reason.setter
    def last_finish_reason(self, value: str | None) -> None:
        self._finish_var.set(value)

    async def stream_text(self, messages: Sequence[dict[str, str]],
                          max_tokens: int | None = None) -> AsyncIterator[str]:
        """`max_tokens` 是给「花钱判据」装的单发闸 —— 思考型模型内部迭代会自己堆 token，
        不封顶的话一条 76 字的输入也能烧出一笔离谱的账（本仓现证过一次）。
        🔴 对思考型模型它还有另一半含义：闸设太小会**静默回空 content**（推理把预算吃光），不是报错。

        🟠 只 yield `delta.content`：StepFun 的思考内容走 `delta.reasoning_content`（p10 现证同一条流里
        reasoning 232 字 / content 55 字），**按契约不外露给 C 端**（`docs/api/ai.md` §2）。
        """
        kwargs = {'max_tokens': max_tokens} if max_tokens else {}
        self.last_usage = None                       # 不残留上一发的数，免得把两次花费记到一条头上
        self.last_finish_reason = None               # 同理由：不残留上一发的截断标记（false "length" 会误触 A 类重发）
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
