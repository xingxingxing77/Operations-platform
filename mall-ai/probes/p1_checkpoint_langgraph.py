"""A1 探针①（免费）：`langgraph-checkpoint-sqlite` 与 `langgraph` 这两枚版本能不能真跑在一起。

判据不是 import 成功，而是**一次带 checkpointer 的 invoke 之后，按同一个 thread_id 能把快照读回来**
（D43 裁决 5 的会话内记忆全靠这一格）。跑不通就不能往批70 里写 `AsyncSqliteSaver`。

用法：`mall-ai/.venv/Scripts/python.exe mall-ai/probes/p1_checkpoint_langgraph.py`
"""

from __future__ import annotations

import asyncio
import importlib.metadata
import os
import sys
import tempfile
from typing import TypedDict

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from langgraph.graph import END, START, StateGraph


class ProbeState(TypedDict, total=False):
    hops: int
    last: str


async def run() -> int:
    print("versions:", {dist: importlib.metadata.version(dist)
                        for dist in ("langgraph", "langgraph-checkpoint", "langgraph-checkpoint-sqlite",
                                     "langchain-openai", "openai", "fastapi", "httpx", "PyJWT")})
    path = os.path.join(tempfile.mkdtemp(prefix="b66-p1-"), "checkpoints.sqlite")
    thread = {"configurable": {"thread_id": "997611:probe-1"}}

    def bump(state: ProbeState) -> ProbeState:
        return {"hops": int(state.get("hops", 0)) + 1, "last": "bump"}

    graph = StateGraph(ProbeState)
    graph.add_node("bump", bump)
    graph.add_edge(START, "bump")
    graph.add_edge("bump", END)

    async with AsyncSqliteSaver.from_conn_string(path) as saver:
        app = graph.compile(checkpointer=saver)
        first = await app.ainvoke({"hops": 0, "last": ""}, thread)
        second = await app.ainvoke({"hops": first["hops"], "last": ""}, thread)
        tup = await saver.aget_tuple(thread)

    failures: list[str] = []
    if first.get("hops") != 1 or second.get("hops") != 2:
        failures.append(f"两跳计数不对：first={first} second={second}")
    if tup is None:
        failures.append("checkpoint 读不回来（aget_tuple 返回 None）")
    else:
        saved = tup.checkpoint.get("channel_values", {})
        if saved.get("hops") != 2:
            failures.append(f"快照里的 hops 不是 2，实得 {saved!r}")
    size = os.path.getsize(path) if os.path.exists(path) else -1
    print(f"sqlite={path} bytes={size}")
    print(f"first={first} second={second} checkpoint_keys={list((tup.checkpoint.get('channel_values') or {}).keys()) if tup else None}")
    if failures:
        print("PROBE1 FAIL")
        for line in failures:
            print("  -", line)
        return 1
    print("PROBE1 PASS：AsyncSqliteSaver × StateGraph 的 put/get 闭环可用，批70 可以按它写")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(run()))
