-- R-P4-4：下单请求号列 + 唯一约束（只覆盖带 X-Mall-Order-Idem 的客户端；H5 不带为 NULL）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 新列无历史值；唯一索引 (member_id, submit_request_no) 允许多个 NULL，所以 H5 的 NULL 行不受影响。
ALTER TABLE oms_order
    ADD COLUMN submit_request_no varchar(64) NULL COMMENT '下单幂等请求号（X-Mall-Order-Idem 原值）',
    ADD UNIQUE KEY uk_member_submit_request_no (member_id, submit_request_no);

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE oms_order DROP INDEX uk_member_submit_request_no, DROP COLUMN submit_request_no;
