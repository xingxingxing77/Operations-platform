"""运营票测试：票的语义与路由层的身份边界。

保护的行为：

1. 运营身份 = 票的 `sub` 落在保留负段（`-adminId`，见 `app/security/auth.py`），判定只此一处；
2. 运营票只能执行营销动作：会员域意图（订单/政策/导购）在路由层被显式拒绝，且零数据访问
   —— 不能靠"拿负号去查会员、查到空"来自然拒绝，因为运营会把「这不是给你看的」误读成「确实没有」；
3. 对照用例：同一句话、同一张图，换回会员票仍然走原来的节点（证明第 2 条拒的是身份，不是这句话）。

运营票带 `chat` 作用域是为了能进入 `chat_stream`（会员票与运营票共用同一条流入口）；
"能聊天"不等于"能查会员数据" —— 那条界线就是上面第 2 条。
"""

from __future__ import annotations

from app.agents.cs import OPERATOR_MEMBER_ONLY, build_graph
from app.security.auth import is_operator_id
from tests.test_cs_graph import ORDER_NEW, ORDER_OLD, StubJava, StubSearch
from tests.test_marketing import OK_AMOUNT


def test_operator_id_is_the_reserved_negative_range() -> None:
    assert is_operator_id(-1) and is_operator_id(-7) and is_operator_id(-999_999)
    assert not is_operator_id(1) and not is_operator_id(997_611)
    assert not is_operator_id(0), "0 不在保留段 —— 票里出现 0 是坏票，该在验票那层被挡掉"
    assert not is_operator_id(None), "票里没有身份 ≠ 运营；⛔ 不许把坏票当运营票放行"


async def test_operator_ticket_reaches_marketing_through_the_real_stream(build_app) -> None:
    """运营票（负号身份）走真实 `/chat/stream`：营销建议照常产出卡片。"""
    from tests.conftest import open_stream

    app = build_app(scope=("chat", "ai:operations"), member_id=-7, pieces=(OK_AMOUNT,))
    status, _, body = await open_stream(app, content="帮我发券做个活动")

    assert status == 200
    assert '"kind":"marketing"' in body or '"kind": "marketing"' in body
    assert "国庆满减券" in body


async def test_operator_ticket_is_refused_on_member_intents_without_touching_channels() -> None:
    java, search = StubJava([ORDER_NEW, ORDER_OLD]), StubSearch()
    graph = build_graph(java, search)

    out = await graph.ainvoke({"user_text": "我的订单怎么还没到？", "member_id": -7, "agent_path": []})

    assert out["finish_reason"] == "operator-member-only"
    assert out["replies"] == [["fixed", {"text": OPERATOR_MEMBER_ONLY}]]
    assert out["agent_path"] == ["classify", "operator", "reply"]
    assert java.calls == [], "会员域通道一次都不许被碰（查到空会让运营读成「确实没有」）"


async def test_member_ticket_still_reaches_member_intents() -> None:
    """对照用例：同一句话、同一张图，会员票照旧走 `order` 节点（上面拒的是身份，不是这句话）。"""
    java = StubJava([ORDER_NEW, ORDER_OLD])
    graph = build_graph(java, StubSearch())

    out = await graph.ainvoke({"user_text": "我的订单怎么还没到？", "member_id": 12, "agent_path": []})

    assert out["finish_reason"] == "order-grounded"
    assert java.calls == [(12, -1, 1, 5)]
