"""按会员的请求频率闸。

为什么需要这一件：仓库里原有的限流都不是按人算的——
`app/cost.py` 里那两条只是进程总量的告警线（到线只打 WARNING，不拦截）。
于是单个会员连续调用花钱的 AI 端点（/retrieval/insight 等）时，
没有任何机制会说"这个人太快了"。
（历史上这条闸先挂在 /chat/stream 上，对话链剔除后由 insight 端点继续消费，语义不变。）

三个设计决定沿用仓库内既有模块的做法：
- 状态保存在进程内（与 `retrieval/cache.py`、`cost.py` 同形，当前部署形态是单进程）；
- 窗口惰性滚动（不挂 timer、不起常驻任务，访问时才推进）；
- 返回判定对象而不是抛异常：被拦下的一次零花费，reason 可机读。

桶的键只能是 member_id：portal 的 `AiTicketService` 每次发票都用 `UUID.randomUUID()`
生成新的 sessionId，按 `session_id`/`thread_id` 限流等于让人通过 `POST /member/ai/ticket`
随意重置配额；IP 也不行——请求经网关以 `127.0.0.1:8000` 进来，XFF 由客户端可控，
且 NAT 后多个会员会并进同一个桶造成误伤。

两条能力边界：
1. 进程内状态意味着上限是每 worker 而不是每集群。当前 uvicorn 单进程（不带 `--workers`），
   等价于全局生效；将来若增加 worker 或副本，生效值会静默变成配置值的 N 倍——不报错，只是更松。
   多实例部署必须把 `mall.ai.rate-limit.backend` 切成 `mysql`（`MySqlMemberRateLimiter`，
   计数在 `ops_ai_rate_bucket` 表里由数据库原子自增），否则上限会静默放大。
2. 固定窗口意味着跨窗口边界的那一分钟理论上能通过 2 倍上限。这与日限额同性质，是接受的取舍。
"""

from __future__ import annotations

import random
import time
from collections import OrderedDict
from dataclasses import dataclass
from typing import Callable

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


class MySqlRateBucketStore:
    """共享固定窗口计数（表 `ops_ai_rate_bucket`，见 `document/sql/upgrade-ops-tables.sql` §3.22）。

    一句原子 upsert 完成"读+加一"，再在同一连接（同一会话）读回本次计数：
    `LAST_INSERT_ID(expr)` 把值写进会话变量，新行返回 1、已存在行返回加一后的值，
    两个进程同时来也不会少记。窗口边界用数据库时钟按整窗对齐（跨实例共享同一个时钟源），
    会话时区差异不影响计数正确性——窗口起点只当键用。

    ⚠️ 被拒的请求也会加一（先加后判的最大值语义）：窗口内计数因此略偏严，
    但不会让被拒方额外受益；`Decision.count` 在拒绝时回退一格，保持"已放行次数"的读数含义。
    """

    #: 旧窗口清理：约每 100 次访问做一次（有界删除，失败不影响本次限流判定）
    CLEANUP_PROBABILITY = 0.01
    CLEANUP_RETAIN_SECONDS = 24 * 3600

    def __init__(self, cfg, *, conn_factory: Callable | None = None,
                 rand: Callable[[], float] = random.random) -> None:
        self._cfg = cfg
        self._conn_factory = conn_factory
        self._rand = rand

    def _connect(self):
        factory = self._conn_factory
        if factory is None:
            from app import db_ops
            factory = db_ops.open_writer
        return factory(self._cfg)

    def hit(self, member_id: int, window_seconds: int) -> tuple[int, int]:
        """记一次并返回 `(当前窗口计数, 距窗口结束秒数)`；数据库异常原样上抛，由调用方定策略。"""
        w = max(1, int(window_seconds))
        conn = self._connect()
        try:
            with conn.cursor() as cur:
                cur.execute(
                    "INSERT INTO ops_ai_rate_bucket (member_id, window_start, request_count)"
                    " VALUES (%s, FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP(NOW(3)) / %s) * %s),"
                    "         LAST_INSERT_ID(1))"
                    " ON DUPLICATE KEY UPDATE request_count = LAST_INSERT_ID(request_count + 1)",
                    (int(member_id), w, w))
                cur.execute(
                    "SELECT LAST_INSERT_ID() AS n,"
                    "       CAST(%s AS SIGNED) - (CAST(UNIX_TIMESTAMP(NOW(3)) AS SIGNED) MOD %s)"
                    "       AS remain", (w, w))
                row = cur.fetchone() or {}
            self._purge_lazily(conn)
            return int(row.get("n") or 0), int(row.get("remain") or 0)
        finally:
            conn.close()

    def _purge_lazily(self, conn) -> None:
        """按概率删除一天前的窗口行；清理失败只吞掉，不把限流打成 500。"""
        if self._rand() >= self.CLEANUP_PROBABILITY:
            return
        try:
            with conn.cursor() as cur:
                cur.execute(
                    "DELETE FROM ops_ai_rate_bucket"
                    " WHERE window_start < DATE_SUB(NOW(3), INTERVAL %s SECOND) LIMIT 1000",
                    (self.CLEANUP_RETAIN_SECONDS,))
        except Exception:  # noqa: BLE001 —— 清理是维护动作，失败留到下一次
            pass


class MySqlMemberRateLimiter:
    """跨进程共享的会员限流闸：接口与 `MemberRateLimiter` 相同（`armed` / `try_acquire` / `stats`）。

    计数库不可用时的态度是配置项而不是猜测：默认失败拒绝（这是花钱路径的保护闸，
    静默失效等于把上限放大到无限）；运维在事故期可显式切 `fail_open=true` 临时放行。
    """

    def __init__(self, store: MySqlRateBucketStore, *, max_requests: int = 0,
                 window_seconds: float = 60.0, fail_open: bool = False) -> None:
        self._store = store
        self._max = max(0, int(max_requests))
        self._window = max(1, int(round(float(window_seconds))))
        self._fail_open = bool(fail_open)
        self._rejected = 0

    @property
    def armed(self) -> bool:
        return self._max > 0

    def stats(self) -> dict:
        return {"backend": "mysql", "max_requests": self._max, "window_seconds": self._window,
                "rejected_total": self._rejected, "fail_open": self._fail_open}

    def try_acquire(self, member_id: int) -> Decision:
        if not self.armed:
            return Decision(True, "off", 0, 0)
        try:
            count, remain = self._store.hit(member_id, self._window)
        except Exception:  # noqa: BLE001 —— 存储层异常按配置的策略收口
            if self._fail_open:
                return Decision(True, "store-unavailable-fail-open", 0, 0)
            return Decision(False, "rate-limit-store-unavailable", self._window + 1, 0)
        if count > self._max:
            self._rejected += 1
            # 拒绝口径与内存版一致：count 报"已放行次数"，被拒这一发不计入
            return Decision(False, "member-rpm-limited", max(1, int(remain) + 1), max(0, count - 1))
        return Decision(True, None, 0, count)


def build_member_limiter(settings):
    """按配置选限流后端：`memory`（缺省，单进程档）/ `mysql`（多实例共享档）。

    未知值当场报错，不静默回退——多实例下静默退回内存档就是限额悄悄放大 N 倍。
    """
    backend = (getattr(settings, "rate_limit_backend", "memory") or "memory").strip().lower()
    if backend == "mysql":
        from app import db_ops
        cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                       database=settings.ops_db_name)
        return MySqlMemberRateLimiter(
            MySqlRateBucketStore(cfg),
            max_requests=int(getattr(settings, "member_requests_per_minute", 20) or 0),
            window_seconds=float(getattr(settings, "rate_limit_window_seconds", 60.0) or 60.0),
            fail_open=bool(getattr(settings, "rate_limit_fail_open", False)))
    if backend == "memory":
        return MemberRateLimiter(
            max_requests=int(getattr(settings, "member_requests_per_minute", 20) or 0),
            window_seconds=float(getattr(settings, "rate_limit_window_seconds", 60.0) or 60.0))
    raise ValueError(f"未知限流后端：{backend!r}（只认 memory/mysql）")
