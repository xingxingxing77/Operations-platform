-- ============================================================================
-- AI · `pms_comment` 增第七列 `ai_suspicion`（A5 的可疑面回写，批257）
-- ============================================================================
-- 归属：`plan/04-AI能力与RAG.md` §8 第 10 行（归档 v3.0 那个 `is_suspicion` 的真欠账）
-- 形状来源：照 `document/sql/upgrade-t54.sql` 的四段式（§1 预检 / §2 唯一有副作用 / §3 验证 / §4 回滚保持注释态）。
-- 纪律：🔴 本文件**不整份执行** —— §1/§3 只读，§2 是唯一有副作用的一段，§4 只在要回滚时放开。
--       执行前必须先备份、执行后按用户口径删备份（本次实执行的留痕见 `logs/2026-10-10-批257-*.md`）。
-- 现库口径：云机 dev 库 `mall`（MySQL 8.0.27）。本批一手预检（2026-10-10 01:1x，`.qoder-tmp/cloud-sql.ps1`）：
--       `cols=23`、六枚 ai_ 列齐（`ai_analyze_time,ai_aspects,ai_keywords,ai_model,ai_quality,ai_sentiment`）、`rows=14`。
-- 🔴 语义两档（与那六列的 `NULL = 未分析` 同源，别糊成一档）：
--       `NULL` = 这一项**没判定**（老行、或模型没带 / 带来的值不在面内）；
--       `'normal'` = 模型明确判定"看不出可疑"。
--       ⛔ 所以本列**不给 DEFAULT 值、也不 COALESCE** —— 给默认就是替每条评价编一个"正常"的结论。
--       取值面在代码侧（`mall-ai/app/analysis/comment_analysis.py::SUSPICIONS`）：
--       normal / no-content / template-repeat / mismatch / ad / abuse（最长 15 字符 ⇒ varchar(24) 有余量）。
-- 🔴 **表名刻意不带库名前缀**（一律 `FROM pms_comment`；⛔ 不写 `mall.` 那种带库名的形态）：
--    本文件被**两份 IT 夹具清单复用**（`mall-admin` 的 `AdminItMiddleware.SCHEMA_SCRIPTS`、
--    `mall-portal` 的 `MallMysqlContainer.SCHEMA_SCRIPTS`），那两处的库名分别是 `mall_admin_it` / `mall_it`、
--    连接账号是受限的 `mall_it` ⇒ 写死 `mall.` 前缀会让容器初始化那一步抛
--    `SELECT command denied to user 'mall_it'@... for table 'pms_comment'`，**整个 admin/portal IT 档全红**
--    （2026-10-10 批260 现证：14 发 ERROR 全落在 `AdminItMiddleware.start`，不是产品码坏了）。
--    同形参照 = `upgrade-t54.sql:50`（那份也是不带前缀写的）。
--    DBA 在 dev 库执行时先 `USE mall;`（或 `mysql -D mall < 本文件`），§1/§3 的只读判据照样成立。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 预检（只读；期望值写在行内注释里）
-- ---------------------------------------------------------------------------
SELECT CONCAT('1.1-ai_suspicion-already-there(expect 0)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment' AND column_name='ai_suspicion';
SELECT CONCAT('1.2-base-columns(expect 23)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment';
SELECT CONCAT('1.3-comment-rows-before=', COUNT(*)) AS r FROM pms_comment;

-- ---------------------------------------------------------------------------
-- 2. 变更（🔴 唯一有副作用的一段）
-- ---------------------------------------------------------------------------
ALTER TABLE `pms_comment`
  ADD COLUMN `ai_suspicion` varchar(24) NULL DEFAULT NULL
    COMMENT 'AI 可疑面 normal|no-content|template-repeat|mismatch|ad|abuse；NULL=未判定（≠正常）'
    AFTER `ai_quality`;

-- ---------------------------------------------------------------------------
-- 3. 验证（只读；每条带期望值。⚪ 空集一律写成 COUNT 形式 —— t54 那轮现证批模式空集什么都不印）
-- ---------------------------------------------------------------------------
SELECT CONCAT('3.1-columns-after(expect 24)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment';
SELECT CONCAT('3.2-ai-seven-present(expect 7)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment'
   AND column_name IN ('ai_sentiment','ai_aspects','ai_keywords','ai_quality','ai_suspicion','ai_model','ai_analyze_time');
-- 🔴 上面这条**列名单里必须有 ai_suspicion 才配得上 expect 7**。本文件第一版把期望写成 7、
--    名单里却只有六枚（漏了 ai_suspicion 自己）⇒ 现库实测回 6，等于这条判据永远验不出"新列在不在"。
--    出包时没拿"名单长度"对一遍期望数，是这条验收集自己的缺陷（记进日志三分法那一栏）。
-- 3.3 🔴 阴性对照「老列一个没少、没被改名」：期望 23（与 §1.2 同数）
SELECT CONCAT('3.3-old-columns-intact(expect 23)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment'
   AND column_name IN ('id','product_id','member_id','order_item_id','member_nick_name','product_name','star',
                       'member_ip','create_time','show_status','product_attribute','collect_couont','read_count',
                       'content','pics','member_icon','replay_count',
                       'ai_sentiment','ai_aspects','ai_keywords','ai_quality','ai_model','ai_analyze_time');
-- 3.4 新列可空且无默认（老代码不感知的可执行形式）：期望 1 行、IS_NULLABLE=YES、COLUMN_DEFAULT=NULL
SELECT CONCAT('3.4-new-col-nullable-no-default(expect YES/NULL)=', IS_NULLABLE, '/', COLUMN_DEFAULT)
  AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment' AND column_name='ai_suspicion';
-- 3.5 🔴 行数不变判据（**期望值取 §1.3 的实测数，本批 = 14**；⛔ 不许写 0 —— t54 那轮就是把种子 dump
--       的「评价面 0 行」当成现库读数，期望写错成 0，现证 4 之后才改对，同 §3.5 那条注释）
SELECT CONCAT('3.5-comment-rows-unchanged(expect 14)=', COUNT(*)) AS r FROM pms_comment;
-- 3.6 新列没被写进任何值（老代码不感知的第二条形式）：期望 0
SELECT CONCAT('3.6-no-suspicion-written(expect 0)=', COUNT(*)) AS r FROM pms_comment
 WHERE ai_suspicion IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 4. 回滚（保持注释态；要回滚时整段放开。顺序与 §2 相反）
-- ---------------------------------------------------------------------------
-- ALTER TABLE `pms_comment` DROP COLUMN `ai_suspicion`;
-- 🔴 回滚前第一问不是"能不能删"而是"这一列里有没有人要读的值"：
--    SELECT COUNT(*) FROM pms_comment WHERE ai_suspicion IS NOT NULL;   -- 非 0 ⇒ 先确认无人依赖再删
