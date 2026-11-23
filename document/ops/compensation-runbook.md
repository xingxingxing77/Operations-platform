# MallOps T3 补偿 / 转人工 runbook（P6-3）

> 配套机器台账：`document/ops/compensation-ledger.yaml`（静态闸 `mall-ai/tests/test_ops_compensation_coverage.py` 钉住覆盖）。
> 现状：注册表 20 条动作、可执行 14 条，**0 条有注册逆操作**；14 条全部走人工。T3 跨域工作流仍为纸面
> （决策 8.48 未拍板实施）——步骤失败或人工 `SKIPPED` 后整个 run 进入 `BLOCKED`，⛔ 不存在自动回滚。

## 通用原则

1. **先留证，再处置**：处置前先读 `GET /ops/executions/{id}` 的 `verify_result` / `before_state` / `after_state`
   与 `ops_audit_event`；`after_state.noop=true` 表示目标态本来就一致（P6-2），不需要反做。
2. **⛔ 不直写业务表**：人工处置也只走业务服务/客服/财务的既有受控入口；`ops_*` 账号没有业务表写权限，
   不要为了“反做”去申请或借用 DBA 直写。
3. **重试 ≠ 反做**：`retry_safe=true` 只表示“修正输入后重走同一修复计划”是安全的；它不会把已经写下的
   副作用撤回。反做必须另有人工流程。
4. **失败/升级一律转人工**：工作流步骤 `FAILED`/`ESCALATED` 后 run 为 `BLOCKED`；没有安全补偿动作，
   ⛔ 不自动重试到成功、⛔ 不自动改回业务状态。
5. **证据行不可清洗**：`pms_sku_stock` 的 sku 98/102 脏值是历史证据，任何处置都不得覆盖。

## reconcile_order_payment

- 反做：无注册逆操作（已付款回退属资金等价，L3）。
- 重试：同键重放安全；只允许经原修复计划/审批链重放，⛔ 不直写 `oms_order`。
- 转人工：财务/支付负责人；带 `execution_id`、`verify_result`、通道查单证据。

## run_timeout_cancel_sweep

- 反做：批量取消没有注册的“恢复取消”动作。
- 重试：单条失败已逐单回滚，留待下一轮扫描；⛔ 不对已取消订单盲目重放。
- 转人工：订单运营/客服；带 execution 的批次与命中订单清单，逐单核对是否误取消。

## reconcile_receive_status

- 反做：无「取消收货」注册动作（把 `status=3` 改回 `2` 属业务写口，不在 ops 自动面）。
- 重试：CAS 0 行即状态已变，`recovery_policy=escalate_human`，⛔ 不自动重试。
- 转人工：订单运营；带 R1/R2 读数与订单收货状态。

## restore_order_visibility

- 反做：无「软删订单」注册动作。
- 重试：恢复本身是 CAS；0 行说明已一致或状态已变，⛔ 不盲目重放。
- 转人工：订单运营；带 `delete_status` 前后读数，确认 `status` 未被顺带改动。

## close_paid_order

- 反做：无「重开订单」注册动作。
- 重试：已是 4 ⇒ 视为已生效；仍等于 `expect_status` 才允许同一条条件写重放；其余转人工。
- 转人工：订单运营/售后；带 C1 读数、执行审计与订单关闭前后状态。

## execute_approved_refund

- 反做：退款通道不可逆，无冲正注册动作。
- 重试：同键重放安全；⛔ 不重复发起新退款。
- 转人工：财务/支付；带退款申请单、通道回执与 `channel_tier`（本地桩不真退，导语写「通道未验」）。

## reconcile_refund_status

- 反做：无逆操作；该动作只把通道权威结果回填到申请单。
- 重试：可重新查单；通道说不清保持 `unknown`，⛔ 不猜成功。
- 转人工：财务/支付；带申请单状态、通道查询结果与 `channel_tier`。

## reconcile_seckill_stock

- 反做：无自动逆操作；重推后仍不一致只保留审计行 + 告警。
- 重试：修正输入后可重走同一修复计划；⛔ 不循环重试。
- 转人工：库存/秒杀运营；带 SKU、场次、Redis 余量与 DB 对账读数。

## reconcile_stock_lock_ledger

- 反做：无自动逆操作；`lock_stock` 是按 Σ在途 重算，不是按旧值回滚。
- 重试：修正输入后可重走；⚠️ sku 98/102 是证据行，永不自动改。
- 转人工：库存负责人；带 SKU、Σ在途、偏差行清单与审计。

## reconcile_order_stock_delta

- 反做：无自动逆操作；偏差行按只读复算结果人工复核。
- 重试：修正输入后可重走；MQ 路径 log-only 偏差只报账。
- 转人工：库存负责人；带订单、SKU、偏差行与复算口径。

## return_coupon_by_order

- 反做：无「重新核销券」注册动作；误退券只能由营销/券域人工置回 `use_status=1`。
- 重试：按 `order_id` 精确归还，0 行 = 本就没券或已退过（非异常）。
- 转人工：营销负责人；带券历史行、`order_id/order_sn` 与归还前后 `use_status`。

## handle_return_apply

- 反做：无「撤销确认退货」注册动作。
- 重试：CAS 0 行说明状态已变，⛔ 不自动重试。
- 转人工：售后负责人；带申请单状态、确认退货前后读数与审计。

## reconcile_coupon_quota

- 反做：无自动逆操作；以 `sms_coupon_history` 行数复算为准。
- 重试：修正输入后可重走；异常转人工，⛔ 不循环重试。
- 转人工：营销负责人；带券模板、`receive_count/count` 前后值与 history 行数。

## replay_es_sync_failure

- 反做：无自动逆操作；ES 写错只能由搜索运维按索引修复。
- 重试：失败留在失败账，下一轮重放；⛔ 不无限重试。
- 转人工：搜索运维；带失败账行、ES 文档 id 与重放读数。
