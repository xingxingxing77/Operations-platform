-- E-P5：人工报障业务域覆盖（ops_incident.domain_override + CHECK + G-137 列级 INSERT 授权）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 只动本机 mall 库执行 →
--    两栏验证（information_schema 现证列/CHECK + 关键表数据零漂移）→ 三格全 ✅ 后才删临时备份。
-- 前置：E-P2 的 owner_admin_id 列需已在位（本脚本按 AFTER owner_admin_id 追加；独立增量脚本，不重复 owner 迁移）。
-- 不建外键；存量行 domain_override 保持 NULL，有效域仍按指纹派生（与 E-P2 之前逐字相同）。
-- 增量脚本只执行一次；新建环境由 upgrade-ops-tables.sql §3.1 基线直接含该列与 CHECK。
SET NAMES utf8mb4;
ALTER TABLE mall.ops_incident
  ADD COLUMN `domain_override` CHAR(1) NULL COMMENT '人工报障指定的业务域 A-E；NULL=按 fingerprint 派生' AFTER `owner_admin_id`,
  ADD CONSTRAINT `chk_ops_incident_domain_override`
    CHECK (`domain_override` IS NULL OR `domain_override` IN ('A', 'B', 'C', 'D', 'E'));

-- 最小授权（与 upgrade-ops-user.sql 的 G-137 同步）：
--   ops_writer_admin 只多 domain_override 一列的 INSERT；G-41 原文不动，检测器 ops_writer 不写该列。
GRANT INSERT (domain_override) ON mall.ops_incident TO 'ops_writer_admin'@'%';

-- 验证（执行后手工回读；结构 + 约束 + 授权三栏）：
-- SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE FROM information_schema.COLUMNS
--  WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ops_incident' AND COLUMN_NAME='domain_override';
-- SELECT CONSTRAINT_NAME, CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS
--  WHERE CONSTRAINT_SCHEMA='mall' AND CONSTRAINT_NAME='chk_ops_incident_domain_override';
-- SELECT GRANTEE, TABLE_NAME, COLUMN_NAME, PRIVILEGE_TYPE FROM information_schema.COLUMN_PRIVILEGES
--  WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ops_incident' AND COLUMN_NAME='domain_override'
--    AND GRANTEE IN ('\'ops_writer_admin\'@\'%\'','\'ops_writer\'@\'%\'');

-- 回滚（同样走 D92 四步；先确认无代码引用）：
-- REVOKE INSERT (domain_override) ON mall.ops_incident FROM 'ops_writer_admin'@'%';
-- ALTER TABLE mall.ops_incident DROP CHECK chk_ops_incident_domain_override, DROP COLUMN domain_override;
