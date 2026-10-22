"""checkpoint：把图状态持久化到本地 SQLite。

刻意只用 SQLite（`AsyncSqliteSaver`），不用 RedisSaver：Sa-Token 的登录会话态就在同一个
Redis 实例上，把对话态和登录态塞进同一实例，一次误 FLUSHDB 会同时毁掉两者。
SQLite 落本机文件，与 Redis 没有耦合面。

checkpoint 里不存用户画像——MallState 本来就没有画像字段（见 `app/state.py`）。
"""

from __future__ import annotations

from contextlib import asynccontextmanager
from collections.abc import AsyncIterator
from pathlib import Path

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

BACKEND = "sqlite"
DEFAULT_PATH = ".qoder-tmp/mall-ai-checkpoints.sqlite"


def is_redis_backend() -> bool:
    """存储选型的机器可读标记：测试用它断言 checkpoint 后端不是 Redis（当前实现固定为 SQLite）。"""
    return BACKEND.lower().startswith("redis")


@asynccontextmanager
async def open_checkpoint(path: str = DEFAULT_PATH) -> AsyncIterator[AsyncSqliteSaver]:
    """打开（必要时建库）一个异步 SQLite saver；退出时关连接。"""
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    async with AsyncSqliteSaver.from_conn_string(str(target)) as saver:
        yield saver
