# 支付回调未入账排查（回调丢失 vs 回调被拒）

适用：订单仍为待付款，但支付渠道显示已扣款。目标不是直接补单，而是先分清三种事实：
**回调没来**、**回调来了但被拒**、**本地入账事务回滚**。

## 1. 先取证据，不猜

- 订单快照：`oms_order.status`、`pay_amount`、`payment_time`、`total_amount`。
- 支付事实：主动查单（渠道 `trade_status` 与金额），确认渠道侧是否真的成功。
- 交易事件台账：`ops_trade_event` 里是否有 `pay.callback.received`、`pay.callback.rejected` 与 `order.paid`。
- 消息/attempt 证据：若链路经过 MQ，查 `ops_message_attempt` 的 `delivery_start` / `business_commit`。

## 2. 三种结论的判据

- **回调未送达**：渠道查单成功、本地无任何 `pay.callback.*` 事实、订单仍待付款，且查单金额与应付一致。
  这只能说明"通知没到"，不能推出"渠道没扣款"。
- **回调到达但被拒**：存在 `pay.callback.rejected`，`stage=sign` 表示验签失败，`stage=verdict`
  表示逐字段核对失败。此时要看 `payload` 里的 `trade_status` / `total_amount` 与本地值。
- **入账事务回滚**：有 `pay.callback.received` 但没有 `order.paid`，订单仍待付款，且库存锁定仍在。
  常见原因是库存守卫 `stock >= qty AND lock_stock >= qty` 未满足导致整笔回滚。

## 3. 处置前置条件

- 重复回调是正常的：入账只有把订单从 `status=0` 条件更新为 `status=1` 的那一次会继续扣库存，
  重复通知在幂等守卫就返回 0 行。
- 任何补单/入账动作都需要人工审批；本资料只解释排查顺序，不构成执行授权。
- 金额不一致必须先解释差异来源（币种、精度、优惠分摊），禁止直接取一侧金额入账。
