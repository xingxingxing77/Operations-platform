-- ============================================================================
-- upgrade-ops-l0-lifecycle.sql
-- 补课线 L0a（2026-10-24）：run 生命周期截止/所有权/终结原子化 + 排队到期收口
-- 执行口径：D92 四步硬序（备份 → 只动 cm-mysql 的 mall → 双栏验证 → 删临时备份）
-- 回滚：代码回退 → DROP PROCEDURE mall.ops_run_lifecycle 后重跑 upgrade-ops-user.sql §3.6；
--       新列全可空，⛔ 不必 DROP COLUMN（老代码不感知）；真要回收见文末。
-- 说明：本脚本只改本机 mall 库；⛔ 生产/其他环境归用户/DBA。
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

-- ---------------------------------------------------------------- 1. DDL
ALTER TABLE `ops_diagnosis_run`
  ADD COLUMN `terminal_reason` VARCHAR(191) NULL COMMENT '终态原因（脱敏；L0a）' AFTER `finished_at`,
  ADD COLUMN `snapshot_version` INT UNSIGNED NULL COMMENT '结果快照版本；终态事务 +1（L0a）' AFTER `terminal_reason`,
  ADD COLUMN `plan_generation_status` VARCHAR(32) NULL COMMENT '草稿生成状态（L0a）' AFTER `snapshot_version`,
  ADD COLUMN `plan_generation_reason` VARCHAR(191) NULL COMMENT '草稿失败/跳过原因（L0a）' AFTER `plan_generation_status`,
  ADD COLUMN `queue_deadline_at` DATETIME NULL COMMENT '排队截止（受理 + 120s；L0a）' AFTER `fence`,
  ADD COLUMN `started_at` DATETIME NULL COMMENT '首次领取时间（L0a）' AFTER `queue_deadline_at`,
  ADD COLUMN `deadline_at` DATETIME NULL COMMENT '执行截止（首次领取 + 300s；L0a）' AFTER `started_at`,
  ADD COLUMN `convergence_deadline_at` DATETIME NULL COMMENT '收敛截止（deadline_at + 5s；L0a）' AFTER `deadline_at`,
  ADD KEY `idx_ops_run_claim` (`status`, `queue_deadline_at`),
  ADD KEY `idx_ops_run_recover` (`status`, `lease_until`, `deadline_at`);

-- ---------------------------------------------------------------- 2. 存量回填
UPDATE `ops_diagnosis_run`
   SET `queue_deadline_at` = DATE_ADD(`create_time`, INTERVAL 120 SECOND)
 WHERE `queue_deadline_at` IS NULL;

UPDATE `ops_diagnosis_run`
   SET `convergence_deadline_at` = DATE_ADD(`queue_deadline_at`, INTERVAL 5 SECOND)
 WHERE `convergence_deadline_at` IS NULL;

UPDATE `ops_diagnosis_run`
   SET `started_at` = `create_time`,
       `deadline_at` = DATE_ADD(`create_time`, INTERVAL 300 SECOND),
       `convergence_deadline_at` = DATE_ADD(DATE_ADD(`create_time`, INTERVAL 300 SECOND), INTERVAL 5 SECOND)
 WHERE `status` IN (2, 6) AND `started_at` IS NULL;

-- ---------------------------------------------------------------- 3. 授权
-- 定义者要能写新增列（G-61 的列清单同步扩充）
GRANT UPDATE (queue_deadline_at, started_at, deadline_at, convergence_deadline_at,
              terminal_reason, snapshot_version, plan_generation_status, plan_generation_reason)
  ON mall.ops_diagnosis_run TO 'ops_definer'@'%';
-- admin 建 run 时写入排队截止与收敛截止（G-85 的 INSERT 列清单同步扩充）
GRANT INSERT (queue_deadline_at, convergence_deadline_at)
  ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%';
-- 运行账号不再直写内容列：唯一入口是 op=4 的终态快照
-- （若这里报 1147「no such grant」，说明本来就没授过，可跳过该句继续）
REVOKE UPDATE (hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version)
  ON mall.ops_diagnosis_run FROM 'ops_writer'@'%';

-- ---------------------------------------------------------------- 4. 过程
-- 🔴 已收敛（2026-11-02）：`ops_run_lifecycle` 的定义真源 = `upgrade-ops-user.sql` §3.6。
--    本文件是 2026-10-24 的一次性补课脚本，⛔ 不再重复创建该过程（两份定义曾逐字节相同，
--    日后改一份、重跑另一份会静默回退）。需要重建过程时，跑 `upgrade-ops-user.sql` §3.6。
--
-- ---------------------------------------------------------------- 5. 回滚（真要回收时手工执行）
-- ALTER TABLE `ops_diagnosis_run`
--   DROP KEY `idx_ops_run_recover`, DROP KEY `idx_ops_run_claim`,
--   DROP COLUMN `convergence_deadline_at`, DROP COLUMN `deadline_at`, DROP COLUMN `started_at`,
--   DROP COLUMN `queue_deadline_at`, DROP COLUMN `plan_generation_reason`,
--   DROP COLUMN `plan_generation_status`, DROP COLUMN `snapshot_version`, DROP COLUMN `terminal_reason`;
-- GRANT UPDATE (hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version)
--   ON mall.ops_diagnosis_run TO 'ops_writer'@'%';
