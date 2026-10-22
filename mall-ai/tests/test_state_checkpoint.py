"""会话状态（MallState）与 SQLite checkpoint 的单元测试。

覆盖两件事：
- 确认不使用 RedisSaver——通过源码级文本扫描（`test_no_redis_saver_in_source`）；
- checkpoint 能真实写入 SQLite 并读回——用一个最小的 langgraph 图跑一次往返。

"存在未消费的 interrupt 时重新 invoke"属于行为验证，由探针脚本 probes/p4_interrupt_reinvoke.py 覆盖，
不在本单测里（这里只验证存取，不验证图的中断/恢复行为）。
"""

from __future__ import annotations

from pathlib import Path

from langgraph.graph import END, START, StateGraph

from app import checkpoint
from app.state import MallState, new_state

APP_DIR = Path(__file__).resolve().parent.parent / "app"


def test_new_state_has_the_three_handoff_fields_with_exact_defaults():
    s = new_state(thread_id="7:sess", member_id=7, session_id="sess", scope=("chat",))
    assert s["pending_topic"] is None
    assert s["hop_count"] == 0
    assert s["agent_path"] == []
    assert s["thread_id"] == "7:sess"
    assert s["scope"] == ("chat",)


def test_state_has_no_profile_field():
    """会话画像数据不允许进入 checkpoint：MallState 中不应定义任何画像相关字段。"""
    forbidden = {"profile", "preference", "preferences", "user_hints", "画像"}
    assert not (forbidden & set(MallState.__annotations__)), MallState.__annotations__


def test_checkpoint_backend_is_not_redis():
    assert checkpoint.is_redis_backend() is False
    assert checkpoint.BACKEND == "sqlite"


def test_no_redis_saver_in_source():
    """文本扫描 app/ 下所有源码：RedisSaver 不得被实际使用（禁用理由见 app/checkpoint.py 模块说明）。

    匹配词用 `RedisSaver(`（带左括号）而不是裸 `RedisSaver`——后者会命中说明性文字
    （checkpoint.py 的注释里就写着"禁用 RedisSaver"），那种命中是噪声不是违规。
    """
    hits = [p.name for p in APP_DIR.rglob("*.py") if "RedisSaver(" in p.read_text(encoding="utf-8")]
    assert hits == [], f"禁用的后端出现在：{hits}"


async def test_checkpoint_roundtrip_persists_state(tmp_path):
    """真实运行一个最小图：状态写入 SQLite 文件，并能通过 checkpoint 读回。"""

    async def bump(state: MallState) -> dict:
        return {"hop_count": state.get("hop_count", 0) + 1, "agent_path": state.get("agent_path", []) + ["bump"]}

    graph_builder = StateGraph(MallState)
    graph_builder.add_node("bump", bump)
    graph_builder.add_edge(START, "bump")
    graph_builder.add_edge("bump", END)

    path = tmp_path / "cp.sqlite"
    async with checkpoint.open_checkpoint(str(path)) as saver:
        graph = graph_builder.compile(checkpointer=saver)
        cfg = {"configurable": {"thread_id": "7:sess"}}
        await graph.ainvoke(new_state(thread_id="7:sess", member_id=7, session_id="sess"), cfg)
        snapshot = await graph.aget_state(cfg)
        assert snapshot.values["hop_count"] == 1
        assert snapshot.values["agent_path"] == ["bump"]
    assert path.exists() and path.stat().st_size > 0, "SQLite 文件必须真落盘"
