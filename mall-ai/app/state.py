"""对话图共用的一套 State（批70-3）。

口径（D43 裁决：单进程单图 S1–S5、交接靠三字段）：
- **只有这一套 State**，A3/A4 的节点都用它；不许各 Agent 自带一份（会长出第二套语义）；
- 交接三字段 ``pending_topic`` / ``hop_count`` / ``agent_path`` 是**唯一**的路由状态来源
  —— 浏览器与 Java 都不许复制路由知识；
- ``thread_id`` 由票决定（``{memberId}:{sessionId}``，见 ``main.chat_stream``），
  所以 State 里的 ``member_id``/``session_id`` 只用来**对账与审计**，不参与授权（D43 第 6 条）。

🔴 画像**不进** State/checkpoint（§3.4 记忆红线第 4 条：画像只存会员域表，Redis 只当可丢缓存）。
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
    # —— 交接三字段（D43 冻结）——
    pending_topic: str | None      # 交出去但还没被消费的话题；有值 = 该转场
    hop_count: int                 # 已交接次数；超上限直接收尾，防两个 Agent 互踢
    agent_path: list[str]          # 走过的节点序列，供审计与「同一 traceId 两侧对齐」
    # —— A3 智能客服（批73）——
    # 🔴 只加字段、不改上面任何一条：这三个都是"这一轮算出来的东西"，不是路由状态。
    intent: str                    # 顶层分类结果（ORDER_INQUIRY / POLICY / PRODUCT / CHITCHAT）
    intent_rule: str               # 命中的规则名 —— 判据⑦ 的「意图分类读数」就是它
    grounding: dict                # 交给最终渲染的**依据**：{source, text, hit, orderSn?}
    last_order_sn: str             # 上一轮真查到过的单号（判据②：靠 thread_id 恢复并关联）
    user_text: str                 # 这一轮用户说的话（⛔ 不读 messages 历史：那会引入"哪句算这一轮"的歧义）
    replies: list                  # 回复**计划**：[["verbatim"|"fixed"|"llm"|"ask"|"card"|"sink", 载荷]]，真正吐字的是 SSE 流
    finish_reason: str             # 与 `done.finishReason` 对齐的收尾原因
    # —— A4 购物助手（批74）——
    # 🔴 这三个都**不是**画像：追问次数、上一轮候选价、降级位。画像值走运行期 sink，⛔ 不进这里（判据⑦）。
    ask_retry: int                 # 已经追问过几次（上限 5）
    last_prices: list              # 上一轮推荐的候选价（「太贵了」靠它算新上限）
    degraded: bool                 # 这一轮有没有降级（如画像读超时）⇒ 对外要带 X-AI-Fallback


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
