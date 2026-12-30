---
id: message_async
version: 1
title: 消息与异步链路排查
taxonomy_nodes:
- biz.order.timeout_cancel_missing
- biz.stock.seckill_redis_mismatch
- infra.sync.es_sync_failure
- infra.message.dlq_backlog
- infra.http.5xx_rate_high
- infra.http.p99_high
- infra.db.pool_exhausted
- infra.redis.memory_high
evidence_kinds:
- message_attempt
- rabbitmq_queue
- trade_events
- metric_snapshot
- es_sync_fail_list
---
## 查证顺序
1. 读队列统计与消息尝试记录，确认消息是否投递、是否被消费；
2. 指标类场景核对快照新鲜度与样本阈值（N<20 为低流量证据不足）；
3. 同步失败账有 PENDING 行才算积压。

## 常见误判
- 把「看不到消费记录」读成没投递；
- 用过期或样本不足的快照下结论；
- 死信积压是设计内状态，不产修复动作。

## 停止条件
- 关键证据已覆盖或预算/步数用尽即收口，缺项写 missing_evidence。
