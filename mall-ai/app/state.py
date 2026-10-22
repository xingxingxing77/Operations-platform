"""对话图各节点共用的一套状态。

约定：
- 只有这一套 State，智能客服与购物助手的节点都用它；各 Agent 不许自带一份，否则会长出第二套语义；
- 交接三字段 ``pending_topic`` / ``hop_count`` / ``agent_path`` 是唯一的路由状态来源，
  浏览器与 Java 侧都不许复制路由知识；
- ``thread_id`` 由票决定（``{memberId}:{sessionId}``，见 ``main.chat_stream``），
  State 里的 ``member_id``/``session_id`` 只用于对账与审计，不参与授权判断。

用户画像不进 State 和 checkpoint：画像只存会员域的表，Redis 只当可丢的缓存。
"""

from __future__ import annotations

from typing import Annotated, TypedDict

from langgraph.graph.message import add_messages


class MallState(TypedDict, total=False):
    """图状态。``total=False``：新增字段时老节点不必同步改签名。"""

    # 对话消息（langgraph 的 add_messages reducer：追加而不是覆盖）
    messages: Annotated[list, add_messages]
    # 会话身份（只用于对账/审计，授权看票）
    thread_id: str
    member_id: int
    session_id: str
    scope: tuple[str, ...]
    # —— 交接三字段 ——
    pending_topic: str | None      # 交出去但还没被消费的话题；有值表示该转场
    hop_count: int                 # 已交接次数；超上限直接收尾，防两个 Agent 互踢
    agent_path: list[str]          # 走过的节点序列，供审计和同一 traceId 下两侧对齐
    # —— 智能客服 ——
    # 以下字段都是本轮算出来的值，不是路由状态；新增时只加字段，不改上面已有的约定。
    intent: str                    # 顶层分类结果（ORDER_INQUIRY / POLICY / PRODUCT / CHITCHAT）
    intent_rule: str               # 命中的规则名，用于观测意图分类走的是哪条规则
    grounding: dict                # 交给最终渲染的依据：{source, text, hit, orderSn?}
    last_order_sn: str             # 上一轮真查到过的单号；跨轮靠 thread_id 恢复并关联
    user_text: str                 # 本轮用户说的话；不读 messages 历史，避免"哪句算本轮"的歧义
    replies: list                  # 回复计划：[["verbatim"|"fixed"|"llm"|"ask"|"card"|"sink", 载荷]]，真正吐字发生在 SSE 流
    finish_reason: str             # 与 `done.finishReason` 对齐的收尾原因
    # —— 购物助手 ——
    # 这三个都不是画像：只是追问次数、上一轮候选价和降级标记。画像值只走运行期通道，不进 State。
    ask_retry: int                 # 已经追问过几次（上限 5）
    last_prices: list              # 上一轮推荐的候选价（"太贵了"靠它算新上限）
    degraded: bool                 # 本轮有没有降级（如画像读超时），对外响应要带 X-AI-Fallback


def new_state(*, thread_id: str, member_id: int, session_id: str,
              scope: tuple[str, ...] = ()) -> MallState:
    """起一轮会话的初值。``hop_count=0``、``agent_path=[]`` 是交接三字段的**唯一**初态。"""
    return {
        "messages": [],
        "thread_id": thread_id,
        "member_id": member_id,
        "session_id": session_id,
        "scope": tuple(scope),
        "pending_topic": None,
        "hop_count": 0,
        "agent_path": [],
    }
