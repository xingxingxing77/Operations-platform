"""让 mall-ai 自生成的 `trace_id` 直接充当 Langfuse 的 trace id，并记录一轮对话的完整观测结构。

一次对话在两个地方被描述：日志里的一行（`trace_id=%s …`）和观测平台 UI 里的那条 trace，两者必须指同一次对话。
因此对外契约里的 `done.traceId` 不改字段、只换生产者，用同一个 id 作为关联键，历史记录仍然能对上。

Langfuse（实测版本 `langfuse==4.15.4`）对 trace id 的形状有硬性要求，只能在递给 SDK 之前自己守住：

- `uuid4().hex`（32 位小写十六进制）是它认可的格式 —— 调用
  `client.start_observation(trace_context=TraceContext(trace_id=tid))` 后，observation 的 `trace_id`
  与传入值逐字相等，所以自生成的 id 不需要换格式。
- 带连字符的 `str(uuid4())`（36 位）不行：SDK 只会 WARN「not a valid 32 lowercase hex
  Langfuse trace id. Ignoring trace ID.」，然后静默另起一条 trace —— 日志和 UI 就此对不上，而且不报错；
  在关闭 tracing 的路径上还会抛 `ValueError`。不能指望 SDK 拒绝，它拒绝的方式是"当作没这回事"。

观测面的任何失败都不许改变对话结果：客户端没配起来就整块关闭，span 或打分抛异常只记一行 WARNING。
trace 上报不是请求路径上的必答环节，也不能因为少配三个键就让服务启动失败 ——
`config.py` 的 `OPTIONAL_KEYS` 记录了这三个键是可选配置。

上报内容的边界：
- 子 span 只带可统计的数据（字符数 / intent / usage / 时延），不新增任何对话原文出口：
  root 的 input 仍是用户原文，回复全文不上报（回复是流式逐块 yield 的，代码里没有累计全文的变量，
  要上报全文需要先确定隐私规则）。
- trace 级的会话归组只能靠 `propagate_attributes()` 实现（见 `_attr_ctx`）。
- 降级轮自动打一条 `degraded` 布尔分（`create_score`）：分数在 UI 里可以直接筛选，
  比 metadata 更适合用来定位异常轮次。
"""

from __future__ import annotations

import contextlib
import logging
import re
from typing import Any

from app.security.redact import redact

LOGGER = logging.getLogger(__name__)

#: Langfuse 认可的 trace id 形状 = 32 位小写十六进制（不是 36 位带连字符的 UUID 文本形式）
TRACE_ID_SHAPE = re.compile(r"^[0-9a-f]{32}$")

#: 降级轮自动打的分名（BOOLEAN：1 = 这一轮走了降级），供 UI 按分数筛异常轮次。
DEGRADED_SCORE = "degraded"


def _attr_ctx(session_id: str | None):
    """给 trace 打上会话归属的上下文管理器。

    v4 的 trace 级 `session_id` 只能走 `propagate_attributes()`：实测 `Langfuse.start_observation`
    的参数里没有 session_id（只有 trace_context / name / input 等），手动构造 `TraceContext`
    传不进去。它是 OTel 的上下文管理器，因此用法固定为每次开观测时同步短暂进出，
    不跨 `await` 持有 attach 的 token（跨任务 detach 会丢失或错配）。
    没有 session_id 或接口对不上时退回 `nullcontext`，观测行为不变。
    """
    if not session_id:
        return contextlib.nullcontext()
    try:
        from langfuse import propagate_attributes

        return propagate_attributes(session_id=session_id)
    except Exception as e:  # noqa: BLE001 - 观测面接不上时不许影响对话
        LOGGER.warning("Langfuse session 归组接不上（本轮按无 session 上报）：%s: %s",
                       type(e).__name__, e)
        return contextlib.nullcontext()


def build_client(settings: Any) -> Any | None:
    """三个配置键齐全时构造客户端，缺任意一个返回 None（表示观测能力未开启，不是启动失败）。

    `langfuse` 的 import 刻意放在函数内部：没配这三个键的部署不该因为站点上没装这个包而起不来。
    """
    host = getattr(settings, "langfuse_host", None)
    public_key = getattr(settings, "langfuse_public_key", None)
    secret_key = getattr(settings, "langfuse_secret_key", None)
    if not (host and public_key and secret_key):
        return None
    try:
        from langfuse import Langfuse

        return Langfuse(host=host, public_key=public_key, secret_key=secret_key)
    except Exception as e:  # 包没装或构造失败都不该影响服务启动
        LOGGER.warning("Langfuse 客户端构造失败 ⇒ 观测面关闭（对话照常）：%s: %s", type(e).__name__, e)
        return None


class ChildSpan:
    """子 span 的不抛异常包装：`alive=False` 时所有方法都是空操作。"""

    def __init__(self, obs: Any) -> None:
        self._obs = obs

    @property
    def alive(self) -> bool:
        return self._obs is not None

    def end(self, *, output: Any = None, metadata: dict | None = None,
            level: str | None = None, status_message: str | None = None,
            model: str | None = None, usage_details: dict | None = None) -> bool:
        """结束子 span；失败只记日志，且重复调用只在第一次生效。"""
        if self._obs is None:
            return False
        try:
            kw: dict[str, Any] = {}
            if output is not None:
                kw["output"] = output
            if metadata:
                kw["metadata"] = redact(metadata)
            if level:
                kw["level"] = level
            if status_message:
                kw["status_message"] = status_message[:200]
            if model:
                kw["model"] = model
            if usage_details:
                kw["usage_details"] = usage_details
            self._obs.update(**kw)
            self._obs.end()
            self._obs = None
            return True
        except Exception as e:
            LOGGER.warning("Langfuse 子 span 收口失败（只记日志）：%s: %s", type(e).__name__, e)
            self._obs = None
            return False


class TurnRecorder:
    """一轮对话的 trace 生命周期：轮次开始时建 root，子 span 挂在它下面，结束时收 root。

    所有方法都不会抛异常：观测面失败就失败，对话该成功的仍然成功。
    """

    def __init__(self, client: Any | None, *, trace_id: str, name: str,
                 input_text: str | None = None, session_id: str | None = None) -> None:
        self._client = client
        self._trace_id = trace_id
        self._session_id = session_id
        self._root: Any = None
        self._root_id: str | None = None
        self._ended = False
        if client is None or not TRACE_ID_SHAPE.match(trace_id or ""):
            if client is not None:
                # 形状不对时交给 SDK 只会得到「Ignoring trace ID」，日志与 UI 静默对不上，比不上报更糟
                LOGGER.warning("trace_id=%r 不是 32 位小写十六进制 ⇒ 本轮不上报（关联键形状不对）", trace_id)
            return
        try:
            from langfuse.types import TraceContext

            with _attr_ctx(self._session_id):
                self._root = client.start_observation(
                    trace_context=TraceContext(trace_id=trace_id), name=name, input=input_text)
            self._root_id = getattr(self._root, "id", None)
        except Exception as e:
            LOGGER.warning("trace_id=%s Langfuse root 起不来 ⇒ 本轮观测面关闭：%s: %s",
                           trace_id, type(e).__name__, e)
            self._root = None

    @property
    def alive(self) -> bool:
        return self._root is not None and not self._ended

    def child(self, name: str, *, as_type: str = "span", input: Any = None) -> ChildSpan:
        """在 root 下面开一个子 span（`as_type` 取 v4 枚举：span/generation/tool/chain/retriever）。

        root 没起来或 SDK 抛异常时返回一个空操作的子 span，调用方不需要判断失败。
        """
        if not self.alive or self._root_id is None:
            return ChildSpan(None)
        try:
            from langfuse.types import TraceContext

            with _attr_ctx(self._session_id):
                obs = self._client.start_observation(
                    trace_context=TraceContext(trace_id=self._trace_id, parent_span_id=self._root_id),
                    name=name, as_type=as_type, input=input)
            return ChildSpan(obs)
        except Exception as e:
            LOGGER.warning("Langfuse 子 span %r 起不来（只记日志）：%s: %s", name, type(e).__name__, e)
            return ChildSpan(None)

    def score(self, name: str, *, value: float, data_type: str = "BOOLEAN",
              comment: str | None = None, session_id: str | None = None) -> bool:
        """给这条 trace 打分（降级轮自动打分走这里），失败只记日志。"""
        if not self.alive:
            return False
        try:
            kw: dict[str, Any] = {"name": name, "value": value, "trace_id": self._trace_id,
                                  "data_type": data_type}
            if comment:
                kw["comment"] = comment
            if session_id:
                kw["session_id"] = session_id
            self._client.create_score(**kw)
            return True
        except Exception as e:
            LOGGER.warning("Langfuse 打分失败 name=%r（只记日志）：%s: %s", name, type(e).__name__, e)
            return False

    def end(self, *, output_text: str | None = None, metadata: dict | None = None,
            level: str | None = None, status_message: str | None = None) -> bool:
        """结束 root：metadata 先过 `redact()` 再上报；其中 `aiFallback` 为真时自动补一条
        `degraded` 布尔分。失败只记日志，重复调用只在第一次生效。"""
        if not self.alive:
            return False
        try:
            kw: dict[str, Any] = {"metadata": redact(metadata or {})}
            if output_text is not None:
                kw["output"] = output_text
            if level:
                kw["level"] = level
            if status_message:
                kw["status_message"] = status_message[:200]
            self._root.update(**kw)
            self._root.end()
            # 必须先打分再置 _ended：score() 里有 alive 检查，先置位就再也打不出分了
            if (metadata or {}).get("aiFallback"):
                self.score(DEGRADED_SCORE, value=1, data_type="BOOLEAN",
                           comment=str((metadata or {}).get("finishReason") or "")[:100])
            self._ended = True
            return True
        except Exception as e:
            LOGGER.warning("trace_id=%s Langfuse 上报失败 ⇒ 只记日志、不断对话：%s: %s",
                           self._trace_id, type(e).__name__, e)
            self._ended = True
            return False


def start_turn(client: Any | None, *, trace_id: str, name: str,
               input_text: str | None = None, session_id: str | None = None) -> TurnRecorder:
    """调用方只需要这一行：轮次开始时拿到 recorder，出口处调 `recorder.end(...)` 收尾。

    `session_id` 是服务端权威的会话号（票里的 `sid`）：传了就按它归组，不传则行为不变。
    """
    return TurnRecorder(client, trace_id=trace_id, name=name, input_text=input_text,
                        session_id=session_id)


__all__ = ["TRACE_ID_SHAPE", "DEGRADED_SCORE", "build_client", "start_turn", "TurnRecorder", "ChildSpan"]
