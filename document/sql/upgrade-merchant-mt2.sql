-- B-MT2：商品与库存加商家（pms_product.merchant_id + pms_sku_stock.idx_product_id）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 说明：document/sql/mall.sql 已同步本列与两个索引（新环境由 mall.sql 直接建成）；本脚本用于已存在的旧库。
-- 存量商品全部归平台自营（merchant_id=0）；pms_sku_stock 不加列，归属经 product_id 关到 pms_product。
ALTER TABLE pms_product
  ADD COLUMN merchant_id bigint(20) NOT NULL DEFAULT 0 COMMENT '0=平台自营',
  ADD KEY idx_merchant_status (merchant_id, publish_status);
ALTER TABLE pms_sku_stock
  ADD KEY idx_product_id (product_id);
UPDATE pms_product SET merchant_id = 0 WHERE merchant_id IS NULL;

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE pms_sku_stock DROP INDEX idx_product_id;
-- ALTER TABLE pms_product DROP INDEX idx_merchant_status, DROP COLUMN merchant_id;
