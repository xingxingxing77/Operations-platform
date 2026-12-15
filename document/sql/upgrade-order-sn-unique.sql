-- R-P4-3：给 oms_order.order_sn 加唯一索引（配合 OrderSnSequence 的计数丢失恢复，只做兜底）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 执行前必须先查重（2026-12-15 只读实测：152 行、order_sn 无重复、无 NULL/空值）：
--   SELECT order_sn, COUNT(*) c FROM oms_order WHERE order_sn IS NOT NULL GROUP BY order_sn HAVING c > 1;
ALTER TABLE oms_order ADD UNIQUE KEY uk_order_sn (order_sn);

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE oms_order DROP INDEX uk_order_sn;
