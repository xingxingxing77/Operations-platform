# 商家结算与余额账本（B-MT9）

> 现状（2026-12-20）：B-MT9-1（数据模型与费率配置）、B-MT9-2a（整子单全退运费补记）、B-MT9-2b（结算引擎）、
> B-MT9-3（余额查询与提现打款）、B-MT9-4（月结单与发票）、B-MT9-5（两 realm 前端页面与契约测试）、
> B-MT9-6（全量回归与收口）全部完成；门禁 1059、IT 合跑 796（admin 370 + search 6 + portal 420）、
> `mall-ai` pytest 1414 passed / 34 skipped。设计与验收依据见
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

## 5. 余额与提现打款（B-MT9-3）

- 查询接口：商家面 M9-01 余额、M9-02 流水、M9-03 结算记录（只按上下文 `merchantId` 过滤，忽略 query/body 自报商家）；平台面 P9-07 余额、P9-08 流水（`merchantId` 必填，缺失 400 `SETTLEMENT_PARAM_INVALID`）、P9-09 结算记录（可按商家/子单/时间筛选）。余额行不存在按 0 展示且不建行；余额视图同时返回商家覆盖费率、全局默认与 4 位小数生效费率。
- 提现接口：商家面 M9-04 申请、M9-05 列表、M9-06 详情、M9-07 取消；平台面 P9-10 列表、P9-11 详情、P9-12 审核通过、P9-13 审核拒绝、P9-14 打款。商家面越权/不存在统一 `MERCHANT_RESOURCE_NOT_FOUND` → HTTP 404；平台面不存在为 `SETTLEMENT_NOT_FOUND` → HTTP 404。
- 状态机：`0 待审核 → 1 审核通过待打款 → 2 已打款`；`0 → 3 已拒绝`；`0 → 4 已取消`。审核/取消/打款都用 CAS 更新并带 `WHERE status=原状态`，并发或越级操作返回 409 `WITHDRAWAL_STATUS_CONFLICT`；审核/拒绝/打款记录 `review_by/review_time/review_remark`、`payout_by/payout_time` 等操作人信息。
- 申请（`MerchantWithdrawalService.apply`）：金额必须 > 0、最多 2 位小数、≥ `min_withdrawal_amount`、≤ 可提现余额，否则 400 `WITHDRAWAL_AMOUNT_INVALID`；先锁余额行，再在同一锁内查 `request_no` 幂等（同商家同请求号同金额返回原单，异金额 409 `WITHDRAWAL_DUPLICATE_REQUEST`）。成功后 `available -= amount`、`frozen += amount`，写 `WITHDRAW_APPLY` 账本（`biz_no=WITHDRAW_APPLY:{withdrawalId}`）。
- 取消/拒绝：仅待审核可取消（0→4）或拒绝（0→3），冻结金额退回可提现：`available += amount`、`frozen -= amount`，分别写 `WITHDRAW_CANCEL` / `WITHDRAW_REJECT` 账本。
- 打款（P9-14）：仅审核通过（status=1）可打款；`status=2` 重放直接返回原单（幂等）。
  - `channel=offline`：必须带 `voucher`（线下流水/凭证），缺失 400 `PAYOUT_VOUCHER_REQUIRED`。
  - `channel=local`：走 `PayoutChannel` 本地模拟桩（dev 配 `mall.settlement.payout.channel=local`；日志标注「通道未验」）；通道异常或返回失败时只记 `last_error` 并保持 status=1，不扣冻结；未知通道或未装配通道 400 `PAYOUT_CHANNEL_UNAVAILABLE`。
  - 成功后 CAS `1→2`（`payout_trade_no=PO{withdrawalNo}-1`），`frozen -= amount`、`total_withdrawn += amount`，`available` 不变，写 `WITHDRAW_PAYOUT` 账本；打款只校验冻结余额足够，不校验可用余额，因此审核后因退款冲减导致可用为负时已审核单仍照常打款。
- 并发：申请先锁余额行串行化同商家的请求；打款先 `SELECT ... FOR UPDATE` 锁提现行，保证同一提现只调用一次通道；账本插入与余额更新同事务。
- 错误码（`SettlementErrorCode`，商家/平台面按 `MerchantHttpStatusAdvice`/全局异常处理器映射）：`SETTLEMENT_PARAM_INVALID`(400)、`WITHDRAWAL_AMOUNT_INVALID`(400)、`WITHDRAWAL_STATUS_CONFLICT`(409)、`WITHDRAWAL_DUPLICATE_REQUEST`(409)、`PAYOUT_CHANNEL_UNAVAILABLE`(400)、`PAYOUT_VOUCHER_REQUIRED`(400)。

## 6. 月结单与发票（B-MT9-4）

- 月结单口径（`MerchantStatementService`）：按 `oms_merchant_balance_ledger.create_time` 归自然月；`opening_available/frozen = Σ create_time < start`；`settled_* = 当月 SETTLE 行合计`；`refund_reversal_net = −Σ REFUND_REVERSAL.amount`；`withdrawal_amount = −Σ WITHDRAW_PAYOUT.frozen_change`、`withdrawal_count = COUNT(DISTINCT WITHDRAW_PAYOUT.withdrawal_id)`；`net_service_charge = settled_commission + settled_service_fee − refund_reversal_commission − refund_reversal_service_fee`；`closing_* = opening + 当月变动`。只允许 `month < 当前数据库月`（未结束 409 `STATEMENT_MONTH_NOT_CLOSED`、格式非法 400 `STATEMENT_MONTH_INVALID`）；`(merchant_id, statement_month)` upsert 重复生成幂等；不指定商家时只对有当月流水或有期初余额的商家批量生成。
- 月结单接口：商家 M9-08 列表（月份筛选）、M9-09 详情（非本商家 404）；平台 P9-15 生成（`month` 必填、`merchantId` 可选）、P9-16 列表、P9-17 详情。定时 `SettlementStatementTask`（cron 默认 `0 30 1 1 * ?`，仅 `mall.settlement.statement.enabled=true` 装配，默认 true，独立于结算扫描开关）。
- 发票：`invoice_type=COMMISSION_SERVICE_FEE`，金额取月结单 `net_service_charge`（≤0 400 `INVOICE_AMOUNT_ZERO`）；状态 0 待开票 / 1 已开票 / 2 已拒绝。商家 M9-10 申请（锁月结单行按 `id + merchant_id`，同商家同月已有 0/1 409 `INVOICE_ALREADY_EXISTS`，被拒后可重申，`invoice_no` 撞唯一键重试 3 次仍失败 409 `INVOICE_NO_GENERATE_FAILED`）、M9-11 列表（月份/状态筛选）、M9-12 详情；平台 P9-18 列表（商家/月份/状态筛选）、P9-19 详情、P9-20 开票（必须带 `invoiceCode`+`invoiceNumber`，仅 0 可处理）、P9-21 拒绝（仅 0 可处理）。非 0 状态再处理 409 `INVOICE_STATUS_CONFLICT`；平台面不存在 404 `SETTLEMENT_NOT_FOUND`，商家面越权 404 `MERCHANT_RESOURCE_NOT_FOUND`。

## 7. 前端页面与联调（B-MT9-5）

- 商家 realm（`mall-admin-web`，路由 `/merchant/settlement/**`）：结算总览（余额卡片、费率、最近流水、去提现）、余额流水、子单结算明细、提现管理（申请/详情/取消）、月结单、发票管理（申请/详情），页面只调 `merchantHttp` 的商家面接口，不传 `merchantId`。
- 平台 realm（路由 `/platform/settlement/**`，侧栏入口在 `PlatformMerchantMenu.vue` 的静态 links）：结算配置（全局配置、单商家费率覆盖、费率历史、手动触发扫描）、商家结算账户（余额/流水/子单结算记录）、提现审核（通过/拒绝/线下凭证与本地模拟通道打款，界面标「通道未验」）、月结单管理（生成/列表/详情）、发票管理（登记开票/拒绝/详情）。
- 商家菜单种子 `document/sql/seed-merchant-settlement-menus.sql`（幂等，`realm='merchant'` 6 条；已在原生库执行并登记 schema-changes 2026-12-19 B-MT9-5 节）；`MerchantLayout.vue` 的 `defaultMenus`/`nameToPath` 同步 6 个 name。
- 真接口契约测试 `contract/merchant-contract.spec.ts`：B-MT9 商家结算形状与未登录 401、平台结算形状与未登录 401、写流程（提现申请/取消/审核/线下打款、月结单生成、发票申请/登记开票，由 `CONTRACT_SETTLEMENT_WRITE=1` 开关控制）；静态契约核对 `docs/api/merchant.yaml` 与 `src/apis/merchant.ts` 路径双向一致。

## 8. 对账与回滚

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
