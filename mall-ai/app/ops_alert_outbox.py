# -*- coding: utf-8 -*-
"""告警发件箱读写（P3-2）：写侧入箱、分发器带走；行即审计账。

基本约束：
- 幂等入箱：`dedup_key` 唯一索引兜底，重放 INSERT 返回 False——重复键=已入过，算幂等成功不算错；
- 退避调度：分发失败按 attempts 指数退避写 `next_attempt_at`（在 SQL 里算，防先读后写丢并发）；
  重试耗尽置 DEAD（死信）——死信行留在表里供人工兜底，⛔ 不删行；
- 行是审计账：⛔ 无 DELETE 路径；状态只走 PENDING → SENT / DEAD 单向，⛔ 回头改已终结行。
"""

from __future__ import annotations

import json
from typing import Any, Mapping

import pymysql

# 退避起点 5 秒：分发抖动（webhook 端口没起/网络瞬断）下一轮立刻补上；
# 翻倍到帽 1 小时——真挂了的通知不值得每分钟打一次下游。
DEFAULT_BASE_BACKOFF_SECONDS = 5.0
DEFAULT_MAX_BACKOFF_SECONDS = 3600.0
# 重试耗尽判死信的门槛。取 8：5s 起步第 8 次失败时累计已跨约 42 分钟，
# 覆盖「下游重启几分钟」的所有正常恢复窗口，再耗不尽就该人工看了。
DEFAULT_MAX_ATTEMPTS = 8


def alert_backoff_seconds(attempts: int, *, base: float = DEFAULT_BASE_BACKOFF_SECONDS,
                          max_seconds: float = DEFAULT_MAX_BACKOFF_SECONDS) -> float:
    """第 `attempts` 次失败后的退避秒数：base×2^(attempts-1)，封顶 max_seconds（纯函数，测试可直接量）。"""
    return min(max_seconds, base * (2 ** max(0, attempts - 1)))


class AlertOutboxStore:
    """`ops_alert_outbox` 的最小读写面（复用调用方的 writer 连接；连接需 DictCursor）。"""

    def __init__(self, conn: pymysql.connections.Connection) -> None:
        self._conn = conn

    def enqueue(self, *, dedup_key: str, alert_type: str, payload: Mapping[str, Any],
                incident_id: int | None = None) -> bool:
        """入箱一条告警；返回 True=新入箱、False=重复键（已入过，幂等成功）。

        payload 原样转 JSON 落库（调用方负责脱敏——这里不做内容裁剪，避免两层口径）。
        """
        with self._conn.cursor() as cur:
            cur.execute(
                "INSERT IGNORE INTO ops_alert_outbox"
                " (dedup_key, alert_type, incident_id, payload)"
                " VALUES (%s, %s, %s, %s)",
                (dedup_key, alert_type, incident_id,
                 json.dumps(dict(payload), ensure_ascii=False)))
        self._conn.commit()
        return cur.rowcount == 1

    def fetch_due(self, *, limit: int = 20) -> list[dict]:
        """取到期待发的行：PENDING 且（next_attempt_at 为空或已到时刻），按 id 升序。"""
        with self._conn.cursor() as cur:
            cur.execute(
                "SELECT id, dedup_key, alert_type, incident_id, payload, attempts"
                " FROM ops_alert_outbox"
                " WHERE status = 'PENDING' AND (next_attempt_at IS NULL OR next_attempt_at <= NOW(3))"
                " ORDER BY id LIMIT %s", (int(limit),))
            return list(cur.fetchall())

    def mark_sent(self, row_id: int, *, channel: str) -> None:
        """分发成功记账：终态 SENT + 实际通道 + 送达时刻；attempts+1（成功的尝试也计入）。"""
        with self._conn.cursor() as cur:
            cur.execute(
                "UPDATE ops_alert_outbox"
                " SET status = 'SENT', channel = %s, sent_at = NOW(3), attempts = attempts + 1,"
                "     last_error = NULL, last_error_at = NULL"
                " WHERE id = %s AND status = 'PENDING'",
                (channel, row_id))
        self._conn.commit()

    def mark_failed(self, row_id: int, *, error: str,
                    max_attempts: int = DEFAULT_MAX_ATTEMPTS,
                    base_backoff: float = DEFAULT_BASE_BACKOFF_SECONDS,
                    max_backoff: float = DEFAULT_MAX_BACKOFF_SECONDS) -> str:
        """分发失败记账：attempts+1、指数退避写 next_attempt_at；重试耗尽置 DEAD。

        退避与死信判定都在 SQL 里算（原子，防先读后写丢并发）；返回行的新状态。
        """
        with self._conn.cursor() as cur:
            cur.execute(
                "UPDATE ops_alert_outbox"
                " SET attempts = attempts + 1,"
                "     next_attempt_at = DATE_ADD(NOW(3),"
                "         INTERVAL LEAST(%s, %s * POW(2, attempts)) SECOND),"
                "     status = IF(attempts + 1 >= %s, 'DEAD', 'PENDING'),"
                "     last_error = %s, last_error_at = NOW(3)"
                " WHERE id = %s AND status = 'PENDING'",
                (max_backoff, base_backoff, int(max_attempts), str(error)[:500], row_id))
            self._conn.commit()
            cur.execute("SELECT status FROM ops_alert_outbox WHERE id = %s", (row_id,))
            row = cur.fetchone()
        return str(row["status"]) if row else "PENDING"
