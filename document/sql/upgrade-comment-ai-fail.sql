-- 批199（批165 变更单 §2）· 评价 AI 分析失败账
-- 对象：新表 `pms_comment_ai_fail_log`（与 `pms_es_sync_fail_log` 同形制）
-- 只加不删：不改任何老表；紧急回滚 = 只 revert 代码（表原地保留）
-- 🔴 已执行：2026-10-06 19:5x 于**云机 dev 库 `mall`**（用户明确授权我方执行）
--    证据：`SHOW TABLES LIKE 'pms_comment_ai_fail_log'` 命中；`information_schema.COLUMNS` 11 列
--    （`attempts` 默认 1、`status` 默认 PENDING、`create_time`/`update_time` 均 `CURRENT_TIMESTAMP`）
--    取证 `logs/2026-10-06-批199-批165失败账建表.md`
-- 🔴 生产与其他环境仍未执行，归用户/DBA。

CREATE TABLE IF NOT EXISTS `pms_comment_ai_fail_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `comment_id` bigint NOT NULL COMMENT 'pms_comment.id：要分析的是哪一条评价',
  `product_id` bigint DEFAULT NULL COMMENT 'pms_comment.product_id；重放按商品聚合（批133 的条带锁）时要用它，带上省一次回查',
  `fail_reason` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'http_status=mall-ai 回非 2xx（含 429）/ transport=连不上·超时·形状不对 / queue_full=分析线程池满被丢 / task_error=回写六列自己抛 / shutdown=停机时队列里的残留',
  `attempted_action` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL
      COMMENT '已经判过"该分析还是该跳过"的那一次：analyze（会员提交）/ reanalyze（运维重分析口）；执行之前就丢的取 NULL',
  `attempts` int NOT NULL DEFAULT 1 COMMENT '累计尝试次数（含重放补的那几次），只在同一条 PENDING 上累加',
  `last_error` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL
      COMMENT '最后一手失败读数：异常类名 + message，或本仓失败体 "HTTP 200 + body code=..."，超长按 512 截断',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING'
      COMMENT 'PENDING=这条评价至今没分析成功 / RESOLVED=重放已成功（保留行做审计，⛔ 不删）',
  `replay_time` datetime DEFAULT NULL COMMENT '重放成功的时刻；PENDING 时为 NULL',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_status_create` (`status`,`create_time`) COMMENT '对账只读 PENDING 那一截，按时间取最近若干条',
  KEY `idx_comment` (`comment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评价 AI 分析失败账（与 pms_es_sync_fail_log 同形制）';
