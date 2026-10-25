# 秒杀库存不一致排查（Redis 余量 vs DB 目标余量）

适用：秒杀场次进行中，抢购报"已抢完"或"余量异常"，但数据库看起来还有库存。

## 1. 只读对账口

- `GET /internal/seckill/stock/mismatches?limit=200`（admin，内部令牌）返回活动场次中
  `redisRemaining` 与 `dbRemaining` 不一致的行。
- `dbRemaining = totalStock - occupied`，`occupied` 不含已取消订单。
- 不一致原因只有两类：`KEY_MISSING`（键丢失/未预热）与 `REDIS_DRIFT`（两侧数值不同）。
- 不要用 `KEYS` 扫全库；不要直接写 Redis 键。修复由受控 `reconcile` 动作完成。

## 2. 判据

- `KEY_MISSING`：场次已开始但库存键不存在，CAS 扣减会失败。先确认预热是否执行、键 TTL 是否覆盖场次窗口。
- `REDIS_DRIFT`：两侧数值不同。优先看是否有超时取消回补、重复扣减或人工改动。
- 场次未开始/已结束时出现不一致，多半是 TTL 正常过期，不作为故障。

## 3. 修复边界

- 秒杀余量的修正走 CAS 更新并留审计记录；对账接口本身零写。
- 库存对账动作对 `pms_sku_stock` 的 98/102 两行硬跳过，不得绕过。
- Redis 与数据库无法跨资源原子提交；以对账收敛为准，不宣称"恰好一次"。
