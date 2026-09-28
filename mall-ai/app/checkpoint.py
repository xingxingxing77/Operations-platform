"""checkpoint：图状态落盘（批70-3）。

🔴 **只用 SQLite（:class:`AsyncSqliteSaver`），禁用 RedisSaver**（仓内 grep 自证）：
本仓 Sa-Token 的会话态就在那个 Redis 上，把"对话态"与"登录态"塞进同一实例后，
**一次误 FLUSHDB 会同时杀掉两者**（`Plan-humun.md` §13 末的原话）。
SQLite 落本机文件，与 Redis 无耦合面。

⚠️ checkpoint 里**不存画像**（§3.4 记忆红线第 4 条）—— State 里就没有画像字段（见 ``app/state.py``）。
"""

from __future__ import annotations

from contextlib import asynccontextmanager
from collections.abc import AsyncIterator
from pathlib import Path

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

BACKEND = "sqlite"
DEFAULT_PATH = ".qoder-tmp/mall-ai-checkpoints.sqlite"


def is_redis_backend() -> bool:
    """判据⑧的机器可读位：本模块的选型断言。"""
    return BACKEND.lower().startswith("redis")


@asynccontextmanager
async def open_checkpoint(path: str = DEFAULT_PATH) -> AsyncIterator[AsyncSqliteSaver]:
    """打开（必要时建库）一个异步 SQLite saver；退出时关连接。"""
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    async with AsyncSqliteSaver.from_conn_string(str(target)) as saver:
        yield saver
