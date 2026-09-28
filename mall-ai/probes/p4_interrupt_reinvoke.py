"""探针④（§6.6.2 清单）：**同一 thread 有未消费 interrupt 时，不带 resume 重新 invoke 会怎样**。

为什么必须先跑再写码：State 里交接/追问那几格（`pending_topic`、`ask` 帧的 `collected`/`retryCount`）
的写法取决于这个行为 —— 如果"再 invoke 一次"会**重放节点**并把 interrupt 重复消费，
那 A4 的追问就不能靠"再调一次"来推进，只能靠 `Command(resume=...)`。
⛔ 不许照文档假设写码（§6.6.2 的原话）。

产出三格读数（都打出来，不写成断言 —— 探针只报事实，判据在批73/74 落）：
A. 第一次 invoke：是否停在 interrupt、拿到的 payload 是什么；
B. **不带 resume** 再 invoke 一次：停在哪、payload 是否同一个、`hop_count` 变没变
   （变 = 节点被重放；不变 = 复用了已落盘的状态）；
C. 带 `Command(resume=...)` invoke：能否走完。

运行：`python probes/p4_interrupt_reinvoke.py`（用 mall-ai/.venv 的解释器）。
"""

from __future__ import annotations

import asyncio
from pathlib import Path

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, interrupt

from app.state import MallState, new_state

DB = Path(".qoder-tmp/probe-p4.sqlite")


def _nodes(builder: StateGraph) -> None:
    async def ask_budget(state: MallState) -> dict:
        # 节点被重放时这一行会再执行一次 ⇒ hop_count 是"有没有重放"的探针
        hops = state.get("hop_count", 0) + 1
        answer = interrupt({"question": "预算多少？", "collected": {"category": "耳机"}})
        return {"hop_count": hops, "agent_path": state.get("agent_path", []) + ["ask_budget"],
                "pending_topic": None if answer else "budget"}

    builder.add_node("ask_budget", ask_budget)
    builder.add_edge(START, "ask_budget")
    builder.add_edge("ask_budget", END)


def _interrupts(result: object) -> list[object]:
    if isinstance(result, dict):
        return list(result.get("__interrupt__") or [])
    return []


def _summarize(label: str, result: object) -> None:
    got = _interrupts(result)
    hops = result.get("hop_count") if isinstance(result, dict) else None
    path = result.get("agent_path") if isinstance(result, dict) else None
    print(f"[{label}] interrupts={len(got)} hop_count={hops} agent_path={path}")
    for item in got:
        value = getattr(item, "value", None)
        print(f"[{label}]   interrupt.id={getattr(item, 'id', None)} value={value!r}")


async def main() -> None:
    DB.parent.mkdir(parents=True, exist_ok=True)
    if DB.exists():
        DB.unlink()
    async with AsyncSqliteSaver.from_conn_string(str(DB)) as saver:
        builder = StateGraph(MallState)
        _nodes(builder)
        graph = builder.compile(checkpointer=saver)
        cfg = {"configurable": {"thread_id": "probe:p4"}}
        initial = new_state(thread_id="probe:p4", member_id=1, session_id="p4")

        first = await graph.ainvoke(initial, cfg)
        _summarize("A 首次 invoke", first)

        # B：不带 resume 原样再 invoke 一次 —— 这一格是本探针的全部意义
        second = await graph.ainvoke(initial, cfg)
        _summarize("B 不带 resume 再 invoke", second)

        third = await graph.ainvoke(Command(resume="500 以内"), cfg)
        _summarize("C 带 resume", third)


if __name__ == "__main__":
    asyncio.run(main())
