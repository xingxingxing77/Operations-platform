-- E-P2：异常事件负责人（ops_incident.owner_admin_id + 索引 + 最小授权 G-135/G-136）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 只动本机 mall 库执行 →
--    两栏验证（information_schema 现证结构/索引 + 关键表数据零漂移）→ 三格全 ✅ 后才删临时备份。
-- 不建外键（ops_* 表均不用外键）；存量行保持 NULL（前端显示「待指派」）。
-- 增量脚本只执行一次；新建环境由 upgrade-ops-tables.sql §3.1 基线直接含该列与索引。
SET NAMES utf8mb4;
ALTER TABLE mall.ops_incident
  ADD COLUMN `owner_admin_id` BIGINT UNSIGNED NULL COMMENT '负责人 ums_admin.id；NULL=未指派' AFTER `source`,
  ADD KEY `idx_ops_incident_owner_status` (`owner_admin_id`, `status`);

-- 最小授权（与 upgrade-ops-user.sql 的 G-135/G-136 同步）：
--   只多 owner_admin_id 的 UPDATE；ums_admin 只授负责人展示所需三列，⛔ password/email/icon 等无关列。
GRANT UPDATE (owner_admin_id) ON mall.ops_incident TO 'ops_writer_admin'@'%';
GRANT SELECT (id, username, nick_name) ON mall.ums_admin TO 'ops_reader'@'%', 'ops_writer_admin'@'%';

-- 验证（执行后手工回读；结构 + 授权两栏）：
-- SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE FROM information_schema.COLUMNS
--  WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ops_incident' AND COLUMN_NAME='owner_admin_id';
-- SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME FROM information_schema.STATISTICS
--  WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ops_incident' AND INDEX_NAME='idx_ops_incident_owner_status';
-- SELECT GRANTEE, TABLE_NAME, COLUMN_NAME, PRIVILEGE_TYPE FROM information_schema.COLUMN_PRIVILEGES
--  WHERE TABLE_SCHEMA='mall' AND ((TABLE_NAME='ops_incident' AND GRANTEE='\'ops_writer_admin\'@\'%\'')
--      OR (TABLE_NAME='ums_admin' AND GRANTEE IN ('\'ops_reader\'@\'%\'','\'ops_writer_admin\'@\'%\'')));

-- 回滚（同样走 D92 四步；先确认无代码引用）：
-- REVOKE UPDATE (owner_admin_id) ON mall.ops_incident FROM 'ops_writer_admin'@'%';
-- REVOKE SELECT (id, username, nick_name) ON mall.ums_admin FROM 'ops_reader'@'%', 'ops_writer_admin'@'%';
-- ALTER TABLE mall.ops_incident DROP KEY idx_ops_incident_owner_status, DROP COLUMN owner_admin_id;
