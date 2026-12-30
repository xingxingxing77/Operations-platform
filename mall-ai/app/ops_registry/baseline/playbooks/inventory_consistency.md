---
id: inventory_consistency
version: 1
title: 库存与账实一致性排查
taxonomy_nodes:
- biz.stock.lock_mismatch
- biz.stock.seckill_redis_mismatch
- biz.stock.low_stock
evidence_kinds:
- stock_snapshot
- order_stock_items
- redis_stock_mismatch
---
## 查证顺序
1. 读库存快照核对 stock / lock_stock，判断是否与订单占用一致；
2. 秒杀场景读 Redis 余量与 DB 目标余量对账；
3. 低库存告警不是坏账；不得把伴生读数当第二根因。

## 常见误判
- 把低库存告警当成库存锁定账错误；
- 秒杀案把 DB 侧账实差当主根因（主根因在 Redis 计数）。

## 停止条件
- 库存快照与订单明细已覆盖或预算耗尽即收口，缺项写 missing_evidence。
