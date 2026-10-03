"""批132（乙）：把 mall-ai 自生成的 `trace_id` 原样做成 Langfuse 的 **trace id**。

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
  不能指望它拒（它拒的方式是"假装没这回事"）。

副作用分寸（与批79「入账不许打断主流程」同族）：观测面**任何**失败都不许改变对话的结果 ——
客户端没配起来就整格关闭，上报抛异常只记一行 WARNING。⛔ 不许把 trace 上报接成请求路径上的
第二道必答题，也⛔ 不许因为少配三个键就让服务起不来（那会回退批66 现证的「配齐五键起得来」，
`config.py` 的 `OPTIONAL_KEYS` 注释写着这条）。
"""

from __future__ import annotations

import logging
import re
from typing import Any

from app.security.redact import redact

LOGGER = logging.getLogger(__name__)

#: Langfuse 认的 trace id 形状 = 32 位小写十六进制（不是 36 位带连字符的 UUID 文本形式）
TRACE_ID_SHAPE = re.compile(r"^[0-9a-f]{32}$")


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


def report_turn(client: Any | None, *, trace_id: str, name: str,
                input_text: str | None, output_text: str | None = None,
                metadata: dict | None = None) -> bool:
    """把一轮对话落在 `trace_id` 这条 trace 上。返回「是否真上报了」。

    🔴 本批只落 **turn 级节点**（输入 + 帧数/时延/usage/降级位），⛔ 没有回复全文：
    聊天那条流是逐块 yield 的，仓里**没有**累计全文的变量，为造 trace 去热路径上新加一个
    accumulator 属于反向发明（而且断连那半永远凑不齐）。生成级子 span 与 `usage` 的逐次迭代
    属甲那批 —— 那要有真 UI 反馈才定得出形状。

    ⛔ 本函数永不抛出：观测面挂了就是挂了，对话该成的还得成。
    """
    if client is None:
        return False
    if not TRACE_ID_SHAPE.match(trace_id or ""):
        # 递给 SDK 只会得到「Ignoring trace ID」⇒ 日志与 UI 静默分家，比不上报更坏
        LOGGER.warning("trace_id=%r 不是 32 位小写十六进制 ⇒ 本次不上报（关联键形状不对）", trace_id)
        return False
    try:
        from langfuse.types import TraceContext

        span = client.start_observation(
            trace_context=TraceContext(trace_id=trace_id), name=name, input=input_text)
        span.update(output=output_text, metadata=redact(metadata or {}))
        span.end()
        return True
    except Exception as e:
        LOGGER.warning("trace_id=%s Langfuse 上报失败 ⇒ 只记日志、不断对话：%s: %s",
                       trace_id, type(e).__name__, e)
        return False


__all__ = ["TRACE_ID_SHAPE", "build_client", "report_turn"]
