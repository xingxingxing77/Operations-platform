"""按会员的请求频率闸。

为什么需要这一件：仓库里原有的限流都不是按人算的——
`app/cost.py` 里那两条只是进程总量的告警线（到线只打 WARNING，不拦截），
`app/retrieval/rerank_l2.py` 的五道限额只覆盖 L2 精排那一步。
于是单个会员连续调用 `/chat/stream` 时，没有任何机制会说"这个人太快了"。

三个设计决定沿用仓库内既有模块的做法：
- 状态保存在进程内（与 `retrieval/cache.py`、`cost.py` 同形，当前部署形态是单进程）；
- 窗口惰性滚动（参照 `rerank_l2` 的日窗口滚动：不挂 timer、不起常驻任务，访问时才推进）；
- 返回判定对象而不是抛异常（与 `RerankOutcome` 同形：被拦下的一次零花费，reason 可机读）。

桶的键只能是 member_id：portal 的 `AiTicketService` 每次发票都用 `UUID.randomUUID()`
生成新的 sessionId，按 `session_id`/`thread_id` 限流等于让人通过 `POST /member/ai/ticket`
随意重置配额；IP 也不行——请求经网关以 `127.0.0.1:8000` 进来，XFF 由客户端可控，
且 NAT 后多个会员会并进同一个桶造成误伤。

两条能力边界：
1. 进程内状态意味着上限是每 worker 而不是每集群。当前 uvicorn 单进程（不带 `--workers`），
   等价于全局生效；将来若增加 worker 或副本，生效值会静默变成配置值的 N 倍——不报错，只是更松。
   要真正收紧必须把桶搬到共享存储（Redis 计数或数据库计数），那是另一件事。
2. 固定窗口意味着跨窗口边界的那一分钟理论上能通过 2 倍上限。这与日限额同性质，是接受的取舍。
"""

from __future__ import annotations

import time
from collections import OrderedDict
from dataclasses import dataclass

#: 同时记名的会员数上界。这不是随手取的数：会员桶不允许无界增长——
#: 未经身份校验的洪峰不该能把内存推起来（所以 `armed` 为假时一个桶都不建，见 `try_acquire`
#: 的第一条 if）。构造参数可注入，便于用小容量（如 8）测试会员数超限时的淘汰行为。
MAX_TRACKED_MEMBERS = 4096


@dataclass(frozen=True)
class Decision:
    """一次限流判定。`reason` 是给日志与运维看的机读字段，不属于对外契约（前端只按 HTTP 状态码判 429）。"""

    allowed: bool
    reason: str | None
    retry_after_seconds: int
    count: int


class MemberRateLimiter:
    """会员级请求频率闸：固定窗口计数，窗口惰性滚动。"""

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
            # 关闭状态下不建桶：否则未验身份的请求洪峰会先把 Map 填满
            return Decision(True, "off", 0, 0)
        now = self._clock()
        bucket = self._buckets.get(member_id)
        if bucket is None or now - bucket[0] >= self._window:
            bucket = self._buckets[member_id] = [now, 0]      # 窗口滚动（惰性，无 timer）
        self._buckets.move_to_end(member_id)
        if bucket[1] >= self._max:
            self._rejected += 1
            # Retry-After 必须恒大于 0：窗口剩余秒数加 1 秒余量，避免算出 0 让客户端立刻重打
            wait = max(1, int(self._window - (now - bucket[0]) + 1))
            return Decision(False, "member-rpm-limited", wait, bucket[1])
        bucket[1] += 1
        while len(self._buckets) > self._max_tracked:
            self._buckets.popitem(last=False)                 # LRU 收敛：丢最久没来的桶
        return Decision(True, None, 0, bucket[1])
