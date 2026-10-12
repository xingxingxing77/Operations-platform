"""批132（乙）→ 批206：把 mall-ai 自生成的 `trace_id` 原样做成 Langfuse 的 **trace id**，
并把「turn 级单节点」升级成「root + 子 span（图/生成）+ 降级打分」的全程 recorder。

D68 第 3 条的口径是「契约里的 `done.traceId` **不改字段、只换生产者**……等批69 接上 Langfuse 时，
用同一个 id 做关联键，历史读数仍可追」。这一格要的不是新 id，而是让**同一个 id** 在两处都成立：
日志里那一行（`trace_id=%s …`）与 Langfuse UI 里那条 trace 必须指同一次对话。

两条实测把形状钉死（`langfuse==4.15.4`，读数见 `docs/backend/observability.md` §7.1）：

- ✅ `uuid4().hex`（32 位小写十六进制）**正是** Langfuse 认的 trace id 格式 ——
  `client.start_observation(trace_context=TraceContext(trace_id=tid))` 之后 observation 的
  `trace_id` 逐字等于传进去的那个。⇒ 自生成的 id 不用改格式，直接当关联键。
- 🔴 带连字符的 `str(uuid4())`（36 位）**不行**：SDK 要么 WARN「not a valid 32 lowercase hex
  Langfuse trace id. Ignoring trace ID.」 ⇒ **静默另起一条 trace**（日志与 UI 就此分家，
  而且不报错），要么在关 tracing 的路径上抛 `ValueError`。⇒ 形状必须在递给 SDK 之前自己守住，
  不能指望 SDK 拒（它拒的方式是"假装没这回事"）。

副作用分寸（与批79「入账不许打断主流程」同族）：观测面**任何**失败都不许改变对话的结果 ——
客户端没配起来就整格关闭，任何 span/score 抛异常只记一行 WARNING。⛔ 不许把 trace 上报接成请求路径上的
第二道必答题，也⛔ 不许因为少配三个键就让服务起不来（那会回退批66 现证的「配齐五键起得来」，
`config.py` 的 `OPTIONAL_KEYS` 注释写着这条）。

批206 的形状边界（⚠️ 与甲批的分界）：
- 子 span 只带**形状读数**（字符数 / intent / usage / 时延），⛔ 不新增任何原文出口：
  root 的 input 仍是批132 那格的用户原文（既有口径），回复全文依旧不上报（流式逐块 yield，
  仓里没有累计全文变量；要上全文得先定 PII 口径）。
- 🔴 **session 归组已落（批324 甲）**：v4 的 trace 级 `session_id` 只能走 `propagate_attributes()`
  （contextvar/OTel 形状，`start_observation` 签名里没有这个参数 —— 4.15.4 实测），用法 = 每次开观测时
  **同步短暂进出**（见 `_attr_ctx`），⛔ 不跨 await 持 token。真 UI 验证（会话列表能看到归组）在批324 的取证里。
- 降级轮自动打 `degraded` 布尔分（`create_score`）：这是 UI 里筛「坏轮次」的一等入口，
  比 metadata 可过滤。
"""

from __future__ import annotations

import contextlib
import logging
import re
from typing import Any

from app.security.redact import redact

LOGGER = logging.getLogger(__name__)

#: Langfuse 认的 trace id 形状 = 32 位小写十六进制（不是 36 位带连字符的 UUID 文本形式）
TRACE_ID_SHAPE = re.compile(r"^[0-9a-f]{32}$")

#: 降级轮自动打的分名（BOOLEAN：1 = 这一轮走了降级）。UI 按它筛「坏轮次」。
DEGRADED_SCORE = "degraded"


def _attr_ctx(session_id: str | None):
    """批324 甲 · session 归组：v4 的 trace 级 `session_id` **只能**走 `propagate_attributes()`。

    🔴 4.15.4 实测：`Langfuse.start_observation` 的签名里**没有** session_id 参数（只有 trace_context/
    name/input/…那一串）⇒ 手动 `TraceContext` 那条路递不进去，这就是批206 把它留给甲的原因。
    `propagate_attributes` 是 OTel 上下文管理器 ⇒ 用法钉死为**每次开观测时同步短暂进出**：
    ⛔ 不跨 `await` 持着 attach 的 token（跨任务 detach 会丢/错配，OTel 老坑）。
    缺 session_id / 接口变了 ⇒ `nullcontext`（零行为变化，观测面照常）。
    """
    if not session_id:
        return contextlib.nullcontext()
    try:
        from langfuse import propagate_attributes

        return propagate_attributes(session_id=session_id)
    except Exception as e:  # noqa: BLE001 - 观测面接不上不许带走对话（批79 同族）
        LOGGER.warning("Langfuse session 归组接不上（本轮按无 session 上报）：%s: %s",
                       type(e).__name__, e)
        return contextlib.nullcontext()


def build_client(settings: Any) -> Any | None:
    """三键齐 ⇒ 构造客户端；缺任一 ⇒ 返回 None（能力未开，⛔ 不是启动失败）。

    🔴 `langfuse` 的 import 刻意放在函数里：没配这三个键的部署（今天的 dev 就是）
    不该因为站点上没装这个包而起不来。
    """
    host = getattr(settings, "langfuse_host", None)
    public_key = getattr(settings, "langfuse_public_key", None)
    secret_key = getattr(settings, "langfuse_secret_key", None)
    if not (host and public_key and secret_key):
        return None
    try:
        from langfuse import Langfuse

        return Langfuse(host=host, public_key=public_key, secret_key=secret_key)
    except Exception as e:  # 包没装/构造失败都不许带走服务
        LOGGER.warning("Langfuse 客户端构造失败 ⇒ 观测面关闭（对话照常）：%s: %s", type(e).__name__, e)
        return None


class ChildSpan:
    """子 span 的不出错包装。`alive=False` 时所有方法都是 no-op。"""

    def __init__(self, obs: Any) -> None:
        self._obs = obs

    @property
    def alive(self) -> bool:
        return self._obs is not None

    def end(self, *, output: Any = None, metadata: dict | None = None,
            level: str | None = None, status_message: str | None = None,
            model: str | None = None, usage_details: dict | None = None) -> bool:
        """收子 span。🔴 永不抛出、幂等（重复 end 只报第一次）。"""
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
    """一轮对话的 trace 生命周期：root 开在轮次起点，子 span 挂在它下面，end 收 root。

    🔴 全部方法永不抛出：观测面挂了就是挂了，对话该成的还得成。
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
                # 递给 SDK 只会得到「Ignoring trace ID」⇒ 日志与 UI 静默分家，比不上报更坏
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
        """在 root 下面开子 span（`as_type` = span/generation/tool/chain/retriever，v4 枚举）。
        root 没起来 / SDK 抛异常 ⇒ 回一个 no-op 子 span，调用方零感知。"""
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
        """给这条 trace 打分（降级轮自动打分走这里）。🔴 永不抛出。"""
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
        """收 root：metadata 过 `redact()`；metadata 里 `aiFallback` 为真 ⇒ 自动补一枚
        `degraded` 布尔分（UI 筛坏轮次的一等入口）。🔴 永不抛出、幂等。"""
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
            # 🔴 顺序：先打分再标 _ended —— score() 有 alive 检查，先标位它就永远打不出去了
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
    """调用点唯一要写的一行：轮次起点拿 recorder，出口 `recorder.end(...)` 收。

    `session_id` = 服务端权威会话号（票里的 `sid`）⇒ 传了就按它归组（批324 甲），不传零行为变化。
    """
    return TurnRecorder(client, trace_id=trace_id, name=name, input_text=input_text,
                        session_id=session_id)


__all__ = ["TRACE_ID_SHAPE", "DEGRADED_SCORE", "build_client", "start_turn", "TurnRecorder", "ChildSpan"]
