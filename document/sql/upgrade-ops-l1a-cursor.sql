-- ============================================================================
-- upgrade-ops-l1a-cursor.sql
-- 补课线 L1a-2（2026-10-24）：检测器 keyset 游标（每规则一行）
-- 执行口径：D92；回滚：DROP TABLE ops_detect_cursor（检测器回退到单页扫描）
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

CREATE TABLE IF NOT EXISTS `ops_detect_cursor` (
  `rule_id` VARCHAR(16) NOT NULL COMMENT '规则编号 A1/…',
  `cursor_key` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已处理到的稳定键（通常 id）',
  `upper_bound` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '本轮固化上界；0=未在轮内',
  `scan_id` CHAR(32) NULL COMMENT '本轮扫描标识（崩溃恢复用）',
  `rule_version` VARCHAR(32) NOT NULL COMMENT '规则集版本；变更即重置游标',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`rule_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='检测器 keyset 游标（L1a）';

GRANT SELECT, INSERT, UPDATE ON mall.ops_detect_cursor TO 'ops_writer'@'%';
GRANT SELECT ON mall.ops_detect_cursor TO 'ops_reader'@'%';
