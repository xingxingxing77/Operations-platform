"""按保留期清理 LangGraph checkpoint（对话快照）。

为什么先做保留期而不是换存储后端：生产档的 Postgres 方案（`AI_CHECKPOINTER` 开关）从未落地，
而单换后端此刻买不到任何能力——单实例假设同时坐在四个进程内状态上
（SQLite 快照 / `retrieval/cache.py` / `cost.py` / SSE 长连接），只换第一个仍然是单 worker。
真正的风险是快照无限增长：`app/checkpoint.py` 没有任何 ttl、purge、VACUUM，而快照里存着
`user_text` 与 `grounding.text`（渲染后的订单事实：单号、实付、收发货时间，见 `app/state.py`）。
作为 gitignored 的本机文件尚可接受，一旦进共享库就是无界的 PII 存储 ⇒ 保留期排在任何后端搬迁之前。

三个设计选择沿用了仓内既有惯例：进程内对象挂在 `app.state`（同 `member_limiter`）；
惰性判时、不起常驻定时任务（同 `rerank_l2._roll_day`）；方法返回报告对象而不是抛异常。

两条磁盘上的实际结构决定了实现形状（改动前请先核实，别照通用 schema 猜）：
1. 快照库只有 `checkpoints` 和 `writes` 两张表（没有 blobs 表），且 `adelete_thread` 一次
   把两张一起清 ⇒ 测试要断言的是"两张都查不到"，不是三张。
2. `checkpoint` 列是 msgpack 二进制不是 JSON（首字节 0x87 = 七键 fixmap），用 SQL 的
   `json_extract` 取时间戳会直接失败 ⇒ 不许在 SQL 侧取时间戳，必须走 saver 自己的读口
   `aget_tuple()` 拿 `checkpoint["ts"]`。

已知的规模边界：每轮扫描全部 thread（几百条本地读，毫秒级），一天只真跑一次
（`interval_seconds` 闸门）。thread 数上万时这一条要改成按 `MAX(rowid)` 分组取最新行、
或直接换共享存储——那是后续的事，不要现在顺手加"分片扫描"的开关。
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
        self._days = max(0, int(days))          # 0 表示关闭清理（与成本告警阈值的取值规则相同）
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
        """入口闸门：没装配 saver、功能关闭、未到间隔 ⇒ 什么都不做。调用点在流结束的 `finally`，
        所以不影响用户这一轮的帧序与首字延迟（清理一天只真跑一次，落在某个请求的尾巴上）。"""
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
        """真正的删除逻辑。独立成方法是为了让测试可以直接喂 thread 验证，不用等间隔闸门。"""
        moment = now or datetime.now(timezone.utc)
        cutoff = moment - timedelta(days=self._days)
        async with saver.conn.execute("SELECT DISTINCT thread_id FROM checkpoints") as cur:
            rows = await cur.fetchall()
        deleted: list[str] = []
        undated: list[str] = []
        for (thread_id,) in rows:
            stamp = await self._newest_ts(saver, thread_id)
            if stamp is None:
                # 读不出时间就不删：把"解析失败"当成"这一轮过期"等于无声删数据。
                #    这一档会进 PurgeReport 的 undated 字段并出现在日志里，测试同时断言
                #    "真被删掉的 thread"与"因无时间戳被跳过的 thread"两种结果。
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
        # naive/aware 混比会抛 TypeError ⇒ 缺时区一律按 UTC 解释（LangGraph 写入的就是 UTC）
        return stamp if stamp.tzinfo else stamp.replace(tzinfo=timezone.utc)
