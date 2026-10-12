-- 批323 甲（批165 变更单 §失败账加固 · 决策 D92 四步）· `pms_comment_ai_fail_log` 加**唯一兜底**
-- 对象：表 `pms_comment_ai_fail_log`（已存在，本文件只加一列 + 一个唯一键；⛔ 不改任何老列）
-- 语义：把「一条评价最多一条 PENDING」从"先 UPDATE、0 行才 INSERT"的口头约定升级为**数据库兜底** ——
--       虚拟列 pending_key = IF(status='PENDING', comment_id, NULL)：
--         · PENDING 行 ⇒ pending_key = comment_id ⇒ 同 comment 第二条 PENDING 撞唯一键；
--         · RESOLVED 行 ⇒ NULL ⇒ 与任何值都不冲突（可重开新 PENDING，历史行全保留）。
--       撞键时由 `CommentAiService.recordAnalysisFailure` 捕获 DuplicateKeyException 降级回 bumpPending
--       （并发两条只留一行、attempts 累加），详见批323 日志与 `docs/testing.md`。
--
-- 🔴 已执行：2026-10-12 批323 于**本机 dev 库 `mall`**（D92 四步：备份 exit 0 → 本文件先行登记 →
--    ALTER → information_schema 两栏验证）。生产与其他环境归用户/DBA。
-- 回滚（手动，照 D92）：ALTER TABLE `pms_comment_ai_fail_log`
--    DROP INDEX `uk_pending_comment`, DROP COLUMN `pending_key`;
--
-- 登记行见 `docs/database/schema-changes.md`「批323」节。

ALTER TABLE `pms_comment_ai_fail_log`
  ADD COLUMN `pending_key` BIGINT GENERATED ALWAYS AS (IF(`status` = 'PENDING', `comment_id`, NULL)) VIRTUAL
      COMMENT 'PENDING 行的唯一兜底键：=comment_id（同评价只许一条 PENDING）；RESOLVED 行恒 NULL（可重开）',
  ADD UNIQUE KEY `uk_pending_comment` (`pending_key`) COMMENT '并发窗口兜底：同评价最多一条 PENDING（批323 甲）';
