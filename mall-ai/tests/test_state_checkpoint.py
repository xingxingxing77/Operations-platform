"""批70-3：唯一一套 State + SQLite checkpoint。

判据⑧的两半在这里各自钉一角：
- **禁用 RedisSaver** —— 源码级 grep（`test_no_redis_saver_in_source`）；
- checkpoint 真落盘、真读回 —— 一个最小的 langgraph 图跑一次往返。
「未消费 interrupt 时重新 invoke」那半是一手行为读数，走探针 `probes/p4_interrupt_reinvoke.py`，
不在这份单测里（它要断言的是"行为"，不是"能跑"）。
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
    """§3.4 记忆红线第 4 条：画像不许进 checkpoint ⇒ State 里**根本没有**这个概念。"""
    forbidden = {"profile", "preference", "preferences", "user_hints", "画像"}
    assert not (forbidden & set(MallState.__annotations__)), MallState.__annotations__


def test_checkpoint_backend_is_not_redis():
    assert checkpoint.is_redis_backend() is False
    assert checkpoint.BACKEND == "sqlite"


def test_no_redis_saver_in_source():
    """机器可读的 grep 自证：app/ 下不许**使用** RedisSaver（理由见 app/checkpoint.py 抬头）。

    谓词取 `RedisSaver(`（带左括号）而不是裸 `RedisSaver` —— 后者会打中说明性文字
    （checkpoint.py 自己的注释里就写着"禁用 RedisSaver"），那种命中是噪声不是违规。
    """
    hits = [p.name for p in APP_DIR.rglob("*.py") if "RedisSaver(" in p.read_text(encoding="utf-8")]
    assert hits == [], f"禁用的后端出现在：{hits}"


async def test_checkpoint_roundtrip_persists_state(tmp_path):
    """真跑一个最小图，状态落 SQLite 并读得回来。"""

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
