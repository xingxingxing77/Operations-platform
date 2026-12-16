-- B-MT3：购物车与结算分组（oms_cart_item.merchant_id + idx_member_merchant）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：方案/商家维度与多租户/01-实施流程与批次.md §5 MT3、
--          方案/商家维度与多租户/specs/接口清单与测试矩阵.md §2.5、状态投影规格.md §结算重校验。
-- 说明：document/sql/mall.sql 已同步本列、索引与 101 条存量购物车 INSERT 的默认值 0；
--       本脚本用于已存在的旧库。merchant_id 是加购时从 pms_product.merchant_id 取的商品归属快照，
--       只用于展示、分组与结算重校验；0=平台自营。
ALTER TABLE oms_cart_item
  ADD COLUMN merchant_id bigint(20) NOT NULL DEFAULT 0 COMMENT '0=平台自营' AFTER product_attr,
  ADD KEY idx_member_merchant (member_id, merchant_id);
UPDATE oms_cart_item c
  JOIN pms_product p ON p.id = c.product_id
  SET c.merchant_id = p.merchant_id
  WHERE c.merchant_id = 0;

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE oms_cart_item DROP INDEX idx_member_merchant, DROP COLUMN merchant_id;
