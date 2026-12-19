# 商家结算与余额账本（B-MT9）

> 现状（2026-12-19）：B-MT9-1（数据模型与费率配置）、B-MT9-2a（整子单全退运费补记）、B-MT9-2b（结算引擎）已落地；
> 余额/提现打款接口（B-MT9-3）、月结单/发票（B-MT9-4）与前端（B-MT9-5）随后续批次补齐。设计与验收依据见
> [`方案/商家维度与多租户/04-MT9-结算佣金提现方案.md`](../../方案/商家维度与多租户/04-MT9-结算佣金提现方案.md)。

## 1. 数据模型（schema-changes #51/#52）

- `oms_settlement_config`（单行 id=1）：`default_commission_rate` / `default_service_fee_rate`（4 位小数）、`min_withdrawal_amount`、`configured`（0=未显式配置，不结算）、`settle_cursor` / `reversal_cursor`（扫描游标）、`updated_by`。
- `ums_merchant` 加 `commission_rate` / `service_fee_rate`（NULL=用全局默认）。
- `oms_order_return_apply` 加 `freight_refund_amount`（整子单全退时退款执行复核补记；创建售后时为 0）。
- `oms_merchant_rate_log`（费率变更记录，merchant_id=0 为全局默认）、`oms_merchant_settlement`（一子单一行）、`oms_merchant_settlement_adjust`（一售后单一行；PRE_SETTLE/POST_SETTLE）、`oms_merchant_balance`、`oms_merchant_balance_ledger`（不可变账本，`biz_no` 唯一）、`oms_merchant_withdrawal`、`oms_merchant_statement`、`oms_merchant_invoice`。
- 余额恒等式：`available_amount + frozen_amount = total_settled_amount − total_reversed_amount − total_withdrawn_amount`；`available_amount` 可为负（欠款）。

## 2. 配置与费率（P9-01~P9-05）

- `GET/PUT /admin/merchant/settlement/config`：读取自动补默认行 `configured=0`；首次成功保存置 `configured=1` 并写 `oms_merchant_rate_log(merchant_id=0)`。
- `GET/PUT /admin/merchant/settlement/rate/{merchantId}`：单商家覆盖；缺省不改、`clearCommissionRate`/`clearServiceFeeRate=true` 清覆盖；成功修改写费率记录（存生效价值）。
- 校验：`0 ≤ rate ≤ 1`（4 位小数）、**生效**两费率之和 ≤ 1、`min_withdrawal_amount ≥ 0`；改全局默认时复核全部设了覆盖的商家，任一越界整次拒绝（`SETTLEMENT_CONFIG_INVALID`，body code 400）。
- `GET /admin/merchant/settlement/rate-history`：按商家/全局筛选、时间倒序分页。
- 计佣基数 = 子单商品额 − 促销（不含运费）；佣金先算按费率 HALF_UP 到分，服务费 `min(round(基数×服务费率), 基数−佣金)`。

## 3. 结算引擎（B-MT9-2b）

- 可结算：子单 `status=3`、`merchant_id>0`、`legacy=0`、尚无结算行、无处理中售后（售后 `status IN (0,1)` 或 `status=2 且 refund_status IS NULL/≠1`）。
- 计算（`MerchantSettlementCalculator`，HALF_UP 2 位）：`merchant_gross = total_amount − promotion_amount + freight_amount`；`goods_base = total_amount − promotion_amount`；结算前已成功退款按 `gross_a = return_amount + qty×(coupon_amount+integration_amount)`、`goods_base_a = qty×(product_price−promotion_amount)` 扣除；`commission = round(rate×remainingGoods)`，`service_fee = min(round(feeRate×remainingGoods), remainingGoods−commission)`，`settled_net = remainingGross − commission − service_fee`；数据缺失或 `gross ≠ goodsBase+freight` 时抛异常跳过，不猜金额。
- 三店混购示例（费率 5%/2%）：A `194.55−9.50−3.80=181.25`、A 部分退 1 件净冲减 `95.00−4.75−1.90=88.35` 后 A 净 92.90、B 76.33、C 137.44，合计 **306.67**。
- 入账：写 `oms_merchant_settlement`（`status=1`；结算前已全退 `remainingGross=0` 写 `status=3` 且不入账）+ 每条结算前成功退款写 `PRE_SETTLE` 调整行 + 非零净额写账本 `SETTLE`（`biz_no=SETTLE:{subOrderId}`）与余额 `available += net`、`total_settled += net`。
- 退款冲减：对已结算子单的新成功退款写 `POST_SETTLE` 调整行与账本 `REFUND_REVERSAL`（`biz_no=REFUND:{applyId}`）；累计商品基数算目标佣金/服务费，`delta = max(0, min(target − 已冲, gross))`，`net_reversal = gross − deltaComm − deltaFee ≥ 0`；余额 `available -= net`（可负）、`total_reversed += net`；`reversed_net ≥ settled_amount` 时结算行 `status=2`。
- 游标扫描（`MerchantSettlementSweepService`）：取 `id > cursor` 按 id 升序 `LIMIT batch`（默认 200，上限 1000）；单条独立事务，失败记日志跳过并照样推进游标；取满则游标推进到本批最大 id，未取满回绕 0（下一轮捕获售后拒绝/新成功退款并重试坏数据）。
- 定时与手动：`SettlementScheduleConfig`（`@EnableScheduling`，调度池 2）+ `SettlementSweepTask`（`fixedDelay` 默认 60000ms、初始延迟 15000ms；仅 `mall.settlement.sweep.enabled=true` 装配，dev/prod 开、IT 默认关）；`POST /admin/merchant/settlement/run`（P9-06，可带 `limit`，平台登录态）。`configured=0` 时扫描抛 `SETTLEMENT_CONFIG_NOT_INITIALIZED`（body code 409），定时任务只记 debug 跳过。

## 4. 整子单全退运费（B-MT9-2a）

- 创建售后只算商品金额、`freight_refund_amount=0`。
- 退款执行（`AlipayRefundServiceImpl.refund`，在额度复核与 `bindRefundTrade` 之前）调 `SubOrderFreightRefundService` 短事务：锁子单 → 复核本次未补、无其他非拒绝申请带运费、其他非拒绝申请均已 `refund_status=1`、全部非拒绝申请按明细 `return_quantity` 合计等于子单全部明细 `product_quantity`、`sub_order.freight_amount>0` → 条件更新 `return_amount += freight_amount`、`freight_refund_amount = freight_amount` 并重读上下文。
- 额度复核双金额：明细上限按商品金额（其他申请扣运费），子单上限按商品实付 + 本笔运费；积分/成长值比例基数同样扣运费。包邮（运费 0）无变化。

## 5. 对账与回滚

- 余额恒等式对账：
```sql
SELECT merchant_id, available_amount, frozen_amount, total_settled_amount, total_reversed_amount, total_withdrawn_amount,
       ROUND(available_amount + frozen_amount
             - (total_settled_amount - total_reversed_amount - total_withdrawn_amount), 2) AS diff
FROM oms_merchant_balance
HAVING diff <> 0;
```
- 结算/账本对账（`SETTLE`/`REFUND_REVERSAL`）：
```sql
SELECT l.biz_no, l.entry_type, l.amount, l.sub_order_id, l.return_apply_id, l.create_time
FROM oms_merchant_balance_ledger l
WHERE l.entry_type IN ('SETTLE','REFUND_REVERSAL')
ORDER BY l.id DESC;
```
- 每个子单应只有一条结算行与一条 `SETTLE` 账本；每个售后单至多一条调整行与一条 `REFUND_REVERSAL` 账本（唯一键保证）。
- 回滚：停 `mall.settlement.sweep.enabled=false`（月结单开关见 B-MT9-4）并回退代码；已入账数据保留；表结构按 schema-changes #51/#52 回滚脚本逆序执行（D92 四步）。
