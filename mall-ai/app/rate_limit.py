"""按会员的请求频率闸（批255 · `plan/04` §8 第 13 行那格真欠账）。

为什么需要这一件（一手事实）：仓里现有的两族闸**都不是**按人算的 ——
`app/cost.py:99-110` 那两条是**进程总量**告警线（到线只打 WARNING，不拦），
`app/retrieval/rerank_l2.py:93-121` 那五道只罩着 L2 精排那一步。
⇒ 一个会员连着打 `/chat/stream`，账上没有任何一格会说"这个人太快了"。

三条形状是抄自家的，不是新发明的：
- **状态在进程内**（D43 单进程单图；`retrieval/cache.py` 与 `cost.py` 同口径）；
- **窗口惰性滚动**（`rerank_l2._roll_day` 那套：不挂 timer、不起常驻任务，访问时才滚）；
- **返回判定而不是抛异常**（同 `RerankOutcome`：红的那一发零花费、`reason` 可机读）。

🔴 桶的键只能是 `member_id`：`mall-portal/.../ai/AiTicketService.java:74` 每次发票都
`UUID.randomUUID()` 造一个新 sessionId ⇒ **按 `session_id`/`thread_id` 限流等于让人免费调
`POST /member/ai/ticket` 重置配额**。IP 也不行（请求从网关 `127.0.0.1:8000` 过来，XFF 客户端
可控，且 NAT 后多个会员会并成一桶误伤）。

⚠️ 两条表达能力边界（写在这里而不是等谁来发现）：
1. 进程内 ⇒ 天花板是**每 worker** 而不是每集群。今天等价于全局（uvicorn 单进程、无 `--workers`，
   `docs/operations/runbook.md` 那条启动命令），但哪天加了 worker 或副本，生效值静默变成
   `N × requests_per_minute` —— **没有报错，只是更松**。真要收紧的正解是把桶推到共享存储，
   那要单独成批（Redis 被 `checkpoint.py` 抬头那条爆炸半径裁决挡住，MySQL/PG 计数要 DDL）。
2. 固定窗口 ⇒ 跨窗口边界的那一分钟理论上能过 `2 × 上限`。与 L2 那五道"日上限"同性质，刻意接受。
"""

from __future__ import annotations

import time
from collections import OrderedDict
from dataclasses import dataclass

#: 同时记名的会员数上界。🔴 不是"顺手加的数"：`plan/04` §6.5 那条「⛔ 不是每商品一把放 Map
#: （无界增长）」的口径同样适用于按会员的桶 —— 未验身份的洪峰不该能把内存推起来（所以 `armed`
#: 为假时一个桶都不建，见 `try_acquire` 第一条 if）。构造参数可注入，判据 R9 用 8 打 200 个会员。
MAX_TRACKED_MEMBERS = 4096


@dataclass(frozen=True)
class Decision:
    """一次判定。`reason` 是给日志与运维看的机读位，⛔ 不进对外契约（前端只按 HTTP status 判 429）。"""

    allowed: bool
    reason: str | None
    retry_after_seconds: int
    count: int


class MemberRateLimiter:
    """滑动起步、固定窗口滚动的会员级请求闸。"""

    def __init__(self, *, max_requests: int = 0, window_seconds: float = 60.0,
                 clock=time.monotonic, max_tracked: int = MAX_TRACKED_MEMBERS) -> None:
        self._max = max(0, int(max_requests))
        self._window = float(window_seconds)
        self._clock = clock
        self._max_tracked = max(1, int(max_tracked))
        # member_id -> [窗口起点, 已计数]。OrderedDict 的弹出顺序 = 最久没来过的那个桶。
        self._buckets: OrderedDict[int, list] = OrderedDict()
        self._rejected = 0

    @property
    def armed(self) -> bool:
        return self._max > 0

    def stats(self) -> dict:
        """给日志与 /health 那类读数面用的形状（不含任何会员身份以外的信息）。"""
        return {"tracked_members": len(self._buckets), "rejected_total": self._rejected,
                "max_requests": self._max, "window_seconds": self._window}

    def try_acquire(self, member_id: int) -> Decision:
        if not self.armed:
            # ⛔ 关闭时不建桶：否则匿名洪峰先把 Map 填满
            return Decision(True, "off", 0, 0)
        now = self._clock()
        bucket = self._buckets.get(member_id)
        if bucket is None or now - bucket[0] >= self._window:
            bucket = self._buckets[member_id] = [now, 0]      # 窗口滚动（惰性，无 timer）
        self._buckets.move_to_end(member_id)
        if bucket[1] >= self._max:
            self._rejected += 1
            # Retry-After 恒 > 0（判据 R1 钉它）：窗口剩下的秒数 + 1 的余量，避免算出 0 让客户端立刻重打
            wait = max(1, int(self._window - (now - bucket[0]) + 1))
            return Decision(False, "member-rpm-limited", wait, bucket[1])
        bucket[1] += 1
        while len(self._buckets) > self._max_tracked:
            self._buckets.popitem(last=False)                 # LRU 收敛：丢最久没来的桶
        return Decision(True, None, 0, bucket[1])
