-- ============================================================================
-- upgrade-ops-l4c-job-health.sql
-- 补课线 L4c（2026-10-24）：任务运行账（worker / 检测器 / 观察器 / 健康巡检）
--
-- 为什么单独一张表：健康判断不能由被监控进程自己说"我还活着"。
--   每个作业在一轮工作开始/成功/失败时写一行心跳；独立巡检进程（jobs/ops_health.py）
--   按 heartbeat/deadline 契约判定 stale/missing，并建立系统类 incident。
--
-- 口径：
--   ① `last_success_at` 只在**真正完成预定工作**时更新（空转一轮不算成功）。
--   ② `enabled=0` 是显式停用；⛔ 把"没启动"自动当停用（missing 必须可见）。
--   ③ 只有 writer 能写；reader/admin 只读。
--
-- 执行口径 D92 四步；回滚：DROP TABLE ops_job_heartbeat（先停巡检写入）。
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

CREATE TABLE IF NOT EXISTS `ops_job_heartbeat` (
  `job_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '稳定作业标识：ops_worker / ops_detect / ops_observe / ops_health',
  `instance_id` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '实例标识（host:pid 或 worker_id）；同 job 多实例时最后写入者胜出',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '显式停用=0；⛔ 缺失不等于停用',
  `last_started_at` DATETIME(3) NULL COMMENT '最近一轮开始（仅真正的扫描/领取轮）',
  `last_heartbeat_at` DATETIME(3) NULL COMMENT '最近一次存活心跳（每轮）',
  `last_success_at` DATETIME(3) NULL COMMENT '最近一次**完成预定工作**；空转/仅心跳不更新',
  `deadline_at` DATETIME(3) NULL COMMENT '本轮/本作业的硬截止；过期即 stale',
  `consecutive_failures` INT NOT NULL DEFAULT 0,
  `backlog` INT NULL COMMENT '待处理量（候选 run/规则积压/待采源）；未知留 NULL',
  `last_error_code` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `last_error_at` DATETIME(3) NULL,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`job_id`),
  KEY `idx_job_health_heartbeat` (`last_heartbeat_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='任务运行账（L4c）· 独立巡检据此判 stale/missing';

GRANT SELECT, INSERT, UPDATE ON mall.ops_job_heartbeat TO 'ops_writer'@'%';
GRANT SELECT ON mall.ops_job_heartbeat TO 'ops_reader'@'%';
GRANT SELECT ON mall.ops_job_heartbeat TO 'ops_writer_admin'@'%';

SELECT COUNT(*) AS table_expected_1 FROM information_schema.tables
 WHERE table_schema='mall' AND table_name='ops_job_heartbeat';
SHOW GRANTS FOR 'ops_writer'@'%';
