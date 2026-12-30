---
id: order_payment_consistency
version: 1
title: 订单与支付一致性排查
taxonomy_nodes:
- biz.order.paid_not_posted
- biz.order.payment_amount_mismatch
- biz.order.paid_order_closed
- biz.order.receive_state_conflict
- biz.order.soft_deleted_active
- biz.order.timeout_cancel_missing
- biz.aftersale.refund_not_initiated
- biz.aftersale.refund_status_unknown
- biz.aftersale.refund_done_still_processing
- biz.aftersale.return_refund_mismatch
- biz.order.idempotency_suspect
- biz.order.unshipped_over_sla
evidence_kinds:
- order_snapshot
- payment_facts
- active_pay_query
- order_history
- trade_events
- refund_state
- return_apply_state
---
## 查证顺序
1. 先读订单快照与本地支付事实，确认订单状态、金额、支付时间是否自相矛盾；
2. 涉及通道读数时读通道查单与交易事件，确认回调是否送达、金额是否一致；
3. 有金额差异时以金额证据裁决，不把泛化标题当根因；通道不可用时相关假设保持存疑。

## 常见误判
- 把「本地无回调事件」当作回调丢失的证明（事件缺失不是反证）；
- 通道明确返回未付款/交易刚创建时仍判回调丢失；
- 订单已关闭但仍按正常支付路径解释。

## 停止条件
- 关键证据已覆盖或预算/步数用尽即收口，缺项写 missing_evidence。
