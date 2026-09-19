-- 阶段二：商品评价地基。
-- pms_comment 实测 15 列，既没有 member_id 也没有 order_item_id，
-- 而「谁能评价 / 我的评价 / 一人一单一条」全都依赖这两列，必须先补。
-- 表当前 0 行，可空列与唯一索引均无存量冲突；若已有数据，
-- 先跑：SELECT order_item_id, COUNT(*) FROM pms_comment GROUP BY 1 HAVING COUNT(*) > 1;
-- 回滚：ALTER TABLE pms_comment DROP INDEX uk_order_item, DROP COLUMN order_item_id, DROP COLUMN member_id;
ALTER TABLE pms_comment
    ADD COLUMN member_id     BIGINT NULL COMMENT '会员ID' AFTER product_id,
    ADD COLUMN order_item_id BIGINT NULL COMMENT '订单项ID，防重复评价' AFTER member_id,
    ADD INDEX idx_member_id (member_id),
    ADD UNIQUE KEY uk_order_item (order_item_id);
