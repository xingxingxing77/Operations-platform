"""checkpoint 保留期（批256 · `plan/04` §8 第 1 行改判后的真实待办）。

为什么这件事换成了保留期而不是后端：归档 v3.0 计划把 prod 档写成 Postgres（`AI_CHECKPOINTER` 开关），
那一档从未落地，而"换后端"此刻买不到任何能力 —— 单实例假设同时坐在**四个进程内的面**上
（SQLite 快照 / `retrieval/cache.py` / `cost.py` / SSE 长连接），只换第一个仍然是一 worker。
真正的洞是这里：**`app/checkpoint.py` 全文 35 行，零 ttl、零 purge、零 VACUUM**，而快照里存着
`user_text` 与 `grounding.text`（渲染后的订单事实：单号/实付/收发货时间，`app/state.py:38-40`）。
作为 gitignored 的本机文件可接受，一旦进共享库就是无界 PII 存储 ⇒ 保留期排在任何后端搬迁**之前**。

三条形状是抄自家的：进程内对象挂在 `app.state`（同批255 的 `member_limiter`）、
惰性判时不看墙钟定时器（同 `rerank_l2._roll_day`：⛔ 不起 `asyncio.Task`、不加常驻进程）、
返回报告不抛异常（同 `Decision`/`RerankOutcome`）。

🔴 两条一手事实决定了实现形状（`.qoder-tmp/w2-probe-schema.py` 现证，别照猜改）：
1. `checkpoints` 只有两张表（`checkpoints` + `writes`，**没有 blobs 表**），
   且 `adelete_thread` 一次把两张一起清 ⇒ 判据要断的是"两张都查不到"，不是三张。
2. `checkpoint` 那一列是 **msgpack 二进制不是 JSON**（首字节 `\\x87` = 七键 fixmap），
   `json_extract(checkpoint,'$.ts')` 三条 SQL 全 `FAIL malformed JSON` ⇒
   ⛔ 不许写 SQL 侧取时间戳，必须走 saver 自己的读口 `aget_tuple()` 拿 `checkpoint["ts"]`。

⚠️ 表达能力边界（写在这里而不是等谁来发现）：每轮扫的是**全部 thread**（几百条本地读，毫秒级），
一天只真跑一次（`interval_seconds` 门）。thread 数上万时这一条要改成按 `MAX(rowid)` 分组取最新行、
或直接换共享存储 —— 那是另一个批的事，别在今天顺手加"分片扫描"的开关。
"""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone

LOGGER = logging.getLogger("mall-ai")


@dataclass(frozen=True)
class PurgeReport:
    """一次扫描的结果。`skipped` 非空 = 这一轮**什么都没干**（且要能说出为什么）。"""

    skipped: str | None = None
    threads: int = 0
    deleted: tuple[str, ...] = ()
    undated: tuple[str, ...] = field(default_factory=tuple)

    @property
    def ran(self) -> bool:
        return self.skipped is None


class CheckpointRetention:
    """按"这一 thread 最新一轮的 ts"判过期，过期就整体删掉那个 thread。"""

    def __init__(self, *, days: int = 30, interval_seconds: float = 86_400.0,
                 clock=time.monotonic) -> None:
        self._days = max(0, int(days))          # 0 = 关闭（与成本告警线同口径，⚠️ 与批255 那两枚不同）
        self._interval = float(interval_seconds)
        self._clock = clock
        self._last_run: float | None = None

    @property
    def armed(self) -> bool:
        return self._days > 0

    def stats(self) -> dict:
        return {"retention_days": self._days, "interval_seconds": self._interval,
                "ran_yet": self._last_run is not None}

    async def maybe_run(self, saver) -> PurgeReport:
        """闸门：没装配 saver / 关闭 / 未到间隔 ⇒ 什么都不做。落点在流结束的 `finally`，
        所以用户那一轮的帧序与首字延迟不受影响（一天只有那一次真跑会落进某个请求的尾巴上）。"""
        if saver is None:
            return PurgeReport(skipped="no-saver")
        if not self.armed:
            return PurgeReport(skipped="off")
        now = self._clock()
        if self._last_run is not None and now - self._last_run < self._interval:
            return PurgeReport(skipped="not-due")
        report = await self.purge(saver)
        self._last_run = now
        if report.deleted or report.undated:
            LOGGER.info("checkpoint 保留期扫完：threads=%d 删=%d 无 ts 不删=%d（保留 %d 天）",
                        report.threads, len(report.deleted), len(report.undated), self._days)
        return report

    async def purge(self, saver, *, now: datetime | None = None) -> PurgeReport:
        """真正干活的那半（独立成方法就是为了让判据能直接喂两个 thread，不用等间隔）。"""
        moment = now or datetime.now(timezone.utc)
        cutoff = moment - timedelta(days=self._days)
        async with saver.conn.execute("SELECT DISTINCT thread_id FROM checkpoints") as cur:
            rows = await cur.fetchall()
        deleted: list[str] = []
        undated: list[str] = []
        for (thread_id,) in rows:
            stamp = await self._newest_ts(saver, thread_id)
            if stamp is None:
                # 🔴 读不出时间就**不删**：把"解析失败"演成"这轮过期了"等于无声删数据。
                #    这一档必须能在日志里看见（判据里有阳性对照：真删掉的那格与这一格同时断言）。
                undated.append(thread_id)
                continue
            if stamp < cutoff:
                await saver.adelete_thread(thread_id)   # 官方口：checkpoints + writes 一起清
                deleted.append(thread_id)
        return PurgeReport(threads=len(rows), deleted=tuple(deleted), undated=tuple(undated))

    @staticmethod
    async def _newest_ts(saver, thread_id: str) -> datetime | None:
        """该 thread **最新一轮**的 ts（走 saver 自己的读口 —— 那一列是 msgpack，SQL 抠不出来）。"""
        got = await saver.aget_tuple({"configurable": {"thread_id": thread_id}})
        if got is None:
            return None
        raw = (got.checkpoint or {}).get("ts")
        if not isinstance(raw, str) or not raw.strip():
            return None
        try:
            stamp = datetime.fromisoformat(raw.strip())
        except ValueError:
            return None
        # ⛔ naive/aware 混比会 TypeError ⇒ 缺 tz 一律按 UTC 解释（LangGraph 写的就是 UTC）
        return stamp if stamp.tzinfo else stamp.replace(tzinfo=timezone.utc)
