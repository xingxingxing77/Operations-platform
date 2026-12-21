-- ============================================================================
-- T-54 · `pms_comment` 增六列（A5 评价智能分析的回写面）
-- ============================================================================
-- 归属：A5 / `原 AI 能力设计 04` §6.7
-- 形态来源：🟠 **代定待认可**（A5 原文只有一句「提交 → MQ → Python 分析 → 回写 `ai_*` 列」，六列的名单全仓没有出现过（本轮 `grep -rn "ai_[a-z]\{3,\}" docs plan document` 现证只有 `ums_member_ai_preference` 一族）；本轮按 D71 授权先落地，A5/A6.1 立项后如与判据冲突按那边的改）
-- 纪律：执行前必须全库备份（见 logs/2026-09-29-DDL执行轮-*）；🔴 本文件**不整份执行**——
--       §1 预检与 §3 验证只读，§2 是唯一有副作用的一段，§4 回滚保持注释态。
-- 现库口径：云机 dev 库 `mall`（MySQL 8.0.27）。新建表统一 utf8mb4（`docs/database/schema-changes.md` §建表/改表约定）。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 预检（只读；期望值写在行内注释里）
-- ---------------------------------------------------------------------------
SELECT CONCAT('1.1-ai-columns-already-there(expect 0)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment'
   AND column_name IN ('ai_sentiment','ai_aspects','ai_keywords','ai_quality','ai_model','ai_analyze_time');
SELECT CONCAT('1.2-base-columns(expect 17)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment';
-- ---------------------------------------------------------------------------
-- 2. 变更（🔴 唯一有副作用的一段）
-- ---------------------------------------------------------------------------
ALTER TABLE `pms_comment`
  ADD COLUMN `ai_sentiment`   varchar(16)  NULL DEFAULT NULL COMMENT 'AI 情感标签 positive|neutral|negative；NULL=未分析',
  ADD COLUMN `ai_aspects`     json         NULL DEFAULT NULL COMMENT 'AI 抽取的维度词数组，如 ["续航","降噪"]；不存评价原文',
  ADD COLUMN `ai_keywords`    varchar(255) NULL DEFAULT NULL COMMENT 'AI 关键词，逗号分隔（定长上限，防越写越大）',
  ADD COLUMN `ai_quality`     int(11)      NULL DEFAULT NULL COMMENT '评价质量分 0~100；NULL=未评',
  ADD COLUMN `ai_model`       varchar(64)  NULL DEFAULT NULL COMMENT '产出这条的模型名（换模型可追溯、可重刷）',
  ADD COLUMN `ai_analyze_time` datetime     NULL DEFAULT NULL COMMENT '最后一次分析时间';
-- ---------------------------------------------------------------------------
-- 3. 验证（只读；每条都带期望值，🔴 空集一律写成 COUNT 形式——批内现证 `--table` 批模式下空集什么都不印）
-- ---------------------------------------------------------------------------
SELECT CONCAT('3.1-columns-after(expect 23)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment';
SELECT CONCAT('3.2-ai-six-present(expect 6)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment'
   AND column_name IN ('ai_sentiment','ai_aspects','ai_keywords','ai_quality','ai_model','ai_analyze_time');
-- 3.3 🔴 阴性对照「老列一个没少、没被改名」：期望 17（与 §1.2 同数）
SELECT CONCAT('3.3-old-columns-intact(expect 17)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment'
   AND column_name IN ('id','product_id','member_id','order_item_id','member_nick_name','product_name','star',
                       'member_ip','create_time','show_status','product_attribute','collect_couont','read_count',
                       'content','pics','member_icon','replay_count');
-- 3.4 🔴 新列全部可空且有默认 NULL（老代码不感知）：期望 6
SELECT CONCAT('3.4-new-cols-nullable(expect 6)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment'
   AND column_name LIKE 'ai\_%' AND is_nullable='YES';
-- 3.5 🔴 行数不变判据（**期望 4，不是 0**）：云机 dev 库 pms_comment 现证 4 行（09-29 17:4x），
--       与执行前备份 `.qoder-tmp/mall-postT53-preT54.sql.gz` 里那段 INSERT 的 4 行逐数相等 ⇒ ALTER 没增删行。
--       （本条出包时写的是 expect 0，那是拿 §6.5 ①「评价面 0 行」的**种子 dump** 读数当成了现库读数，已按现证改）
SELECT CONCAT('3.5-comment-rows-unchanged(expect 4)=', COUNT(*)) AS r FROM pms_comment;
-- 3.6 新列没被写进任何值（老代码不感知的可执行形式）：期望 0
SELECT CONCAT('3.6-no-ai-value-written(expect 0)=', COUNT(*)) AS r FROM pms_comment
 WHERE ai_sentiment IS NOT NULL OR ai_aspects IS NOT NULL OR ai_keywords IS NOT NULL
    OR ai_quality IS NOT NULL OR ai_model IS NOT NULL OR ai_analyze_time IS NOT NULL;
-- ---------------------------------------------------------------------------
-- 4. 回滚（保持注释态；要回滚时整段放开，顺序与 §2 相反）
-- ---------------------------------------------------------------------------
-- ALTER TABLE `pms_comment`
--   DROP COLUMN `ai_sentiment`, DROP COLUMN `ai_aspects`, DROP COLUMN `ai_keywords`,
--   DROP COLUMN `ai_quality`, DROP COLUMN `ai_model`, DROP COLUMN `ai_analyze_time`;
