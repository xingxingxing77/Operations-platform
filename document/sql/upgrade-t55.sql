-- ============================================================================
-- T-55 · 新建表 `pms_comment_ai_aspect`（评价按 aspect 维度的聚合面）
-- ============================================================================
-- 归属：A5 / §6.5 ①
-- 形态来源：🟠 **代定待认可**（§6.5 ① 只钉了「评价**按 aspect 维度**，不按单条」（单条一句话，一条一向量会爆量），列清单没写过；本轮按 D71 授权先落地，A5/A6.1 立项后如与判据冲突按那边的改）
-- 纪律：执行前必须全库备份（见 logs/2026-09-29-DDL执行轮-*）；🔴 本文件**不整份执行**——
--       §1 预检与 §3 验证只读，§2 是唯一有副作用的一段，§4 回滚保持注释态。
-- 现库口径：云机 dev 库 `mall`（MySQL 8.0.27）。新建表统一 utf8mb4（`docs/database/schema-changes.md` §建表/改表约定）。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 预检（只读；期望值写在行内注释里）
-- ---------------------------------------------------------------------------
SELECT CONCAT('1.1-exists(expect 0)=', COUNT(*)) AS r FROM information_schema.tables
 WHERE table_schema='mall' AND table_name='pms_comment_ai_aspect';
-- ---------------------------------------------------------------------------
-- 2. 变更（🔴 唯一有副作用的一段）
-- ---------------------------------------------------------------------------
CREATE TABLE `pms_comment_ai_aspect` (
  `id`              bigint(20)  NOT NULL AUTO_INCREMENT,
  `product_id`      bigint(20)  NOT NULL                COMMENT '商品 id；聚合键之一，与 pms_product.id 同型',
  `aspect`          varchar(64) NOT NULL                COMMENT '维度词（续航/降噪/佩戴…）；🔴 不放评价原文',
  `positive_count`  int(11)     NOT NULL DEFAULT 0      COMMENT '该维度正面条数',
  `negative_count`  int(11)     NOT NULL DEFAULT 0      COMMENT '该维度负面条数',
  `sample_count`    int(11)     NOT NULL DEFAULT 0      COMMENT '参与聚合的评价条数（判"证据够不够"用，§6.5 ⑤-6）',
  `update_time`     datetime    NULL DEFAULT NULL       COMMENT '最后一次重算时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_product_aspect` (`product_id`,`aspect`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '评价AI维度聚合（A5 的 pros/cons 来源）' ROW_FORMAT = DYNAMIC;
-- ---------------------------------------------------------------------------
-- 3. 验证（只读；每条都带期望值，🔴 空集一律写成 COUNT 形式——批内现证 `--table` 批模式下空集什么都不印）
-- ---------------------------------------------------------------------------
SELECT CONCAT('3.1-col-count(expect 7)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment_ai_aspect';
-- 🔴 期望值要按 **DISTINCT index_name** 数：这个唯一键是 (product_id, aspect) 两列，
--    information_schema.statistics **一列一行** ⇒ COUNT(*) 天然是 2（出包时把 expect 写成 1 是错的，17:4x 现证后改）
SELECT CONCAT('3.2-uk-distinct-name(expect 1)=', COUNT(DISTINCT index_name)) AS r FROM information_schema.statistics
 WHERE table_schema='mall' AND table_name='pms_comment_ai_aspect' AND index_name='uk_product_aspect' AND non_unique=0;
SELECT CONCAT('3.2b-uk-cols(expect product_id,aspect)=', GROUP_CONCAT(column_name ORDER BY seq_in_index)) AS r
 FROM information_schema.statistics WHERE table_schema='mall' AND table_name='pms_comment_ai_aspect'
   AND index_name='uk_product_aspect';
-- 3.3 🔴 阴性对照「没把评价原文/会员标识塞进聚合表」：期望 0
SELECT CONCAT('3.3-no-sensitive-cols(expect 0)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_comment_ai_aspect'
   AND (column_name LIKE '%content%' OR column_name LIKE '%member%' OR column_name LIKE '%nick%'
        OR column_name LIKE '%phone%' OR column_name LIKE '%icon%' OR column_name LIKE '%ip%');
SELECT CONCAT('3.4-charset(expect utf8mb4)=', IFNULL(TABLE_COLLATION,'-')) AS r FROM information_schema.tables
 WHERE table_schema='mall' AND table_name='pms_comment_ai_aspect';
-- ---------------------------------------------------------------------------
-- 4. 回滚（保持注释态；要回滚时整段放开，顺序与 §2 相反）
-- ---------------------------------------------------------------------------
-- DROP TABLE IF EXISTS `pms_comment_ai_aspect`;
