-- B-MT9-1：退款申请记录运费退款金额（整子单全退时，退款执行阶段复核后补记到最后一笔成功退款）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：方案/商家维度与多租户/04-MT9-结算佣金提现方案.md §5.2/§6.2；创建售后时为 0。
ALTER TABLE `oms_order_return_apply`
  ADD COLUMN `freight_refund_amount` decimal(10,2) NOT NULL DEFAULT 0.00
  COMMENT '本次退款中包含的运费（退款执行时复核为最后一笔凑齐全退的那一笔；创建售后时为 0）'
  AFTER `return_amount`;

-- 回滚（按 D92 四步；先回退代码）：
-- ALTER TABLE oms_order_return_apply DROP COLUMN freight_refund_amount;
