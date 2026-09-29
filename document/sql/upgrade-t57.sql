-- ============================================================================
-- T-57 · 新建视图 `v_ai_product_overview` 与 `v_ai_comment_aspect`（A6.1 白名单面）
-- ============================================================================
-- 归属：A6.1 四道闸门第 1 道
-- 形态来源：🟠 **代定待认可**（A6.1 只写了「`v_ai_*` 白名单」这一句，具体有哪几个视图、暴露哪些列从没定过 ⇒ 本轮只出**最小两片**，列名逐条现查自 information_schema（⛔ 不凭记忆造列）；本轮按 D71 授权先落地，A5/A6.1 立项后如与判据冲突按那边的改）
-- 纪律：执行前必须全库备份（见 logs/2026-09-29-DDL执行轮-*）；🔴 本文件**不整份执行**——
--       §1 预检与 §3 验证只读，§2 是唯一有副作用的一段，§4 回滚保持注释态。
-- 现库口径：云机 dev 库 `mall`（MySQL 8.0.27）。新建表统一 utf8mb4（`docs/database/schema-changes.md` §建表/改表约定）。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 预检（只读；期望值写在行内注释里）
-- ---------------------------------------------------------------------------
SELECT CONCAT('1.1-v_ai-exists(expect 0)=', COUNT(*)) AS r FROM information_schema.tables
 WHERE table_schema='mall' AND table_type='VIEW' AND table_name LIKE 'v\_ai\_%';
SELECT CONCAT('1.2-source-cols-present(expect 8)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='pms_product'
   AND column_name IN ('id','name','sub_title','price','promotion_price','stock','sale','publish_status');
-- ---------------------------------------------------------------------------
-- 2. 变更（🔴 唯一有副作用的一段）
-- ---------------------------------------------------------------------------
CREATE OR REPLACE VIEW `v_ai_product_overview` AS
SELECT `p`.`id`             AS `product_id`,
       `p`.`name`           AS `product_name`,
       `p`.`sub_title`      AS `sub_title`,
       `p`.`price`          AS `price`,
       `p`.`promotion_price` AS `promotion_price`,
       `p`.`stock`          AS `stock`,
       `p`.`sale`           AS `sale`,
       `p`.`publish_status` AS `publish_status`
  FROM `pms_product` `p`
 WHERE `p`.`delete_status` = 0 AND `p`.`publish_status` = 1;

CREATE OR REPLACE VIEW `v_ai_comment_aspect` AS
SELECT `a`.`product_id`     AS `product_id`,
       `a`.`aspect`         AS `aspect`,
       `a`.`positive_count` AS `positive_count`,
       `a`.`negative_count` AS `negative_count`,
       `a`.`sample_count`   AS `sample_count`,
       `a`.`update_time`    AS `update_time`
  FROM `pms_comment_ai_aspect` `a`;
-- ---------------------------------------------------------------------------
-- 3. 验证（只读；每条都带期望值，🔴 空集一律写成 COUNT 形式——批内现证 `--table` 批模式下空集什么都不印）
-- ---------------------------------------------------------------------------
SELECT CONCAT('3.1-views-now(expect 2)=', COUNT(*)) AS r FROM information_schema.tables
 WHERE table_schema='mall' AND table_type='VIEW' AND table_name LIKE 'v\_ai\_%';
SELECT CONCAT('3.2-cols-exposed(expect 14)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name IN ('v_ai_product_overview','v_ai_comment_aspect');
-- 3.3 🔴 阴性对照（A6.1 脱敏黑名单的**可执行形式**）：视图暴露列里不得有会员标识/手机/密码/图片位，期望 0
SELECT CONCAT('3.3-no-sensitive-exposure(expect 0)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name IN ('v_ai_product_overview','v_ai_comment_aspect')
   AND (column_name LIKE '%member%' OR column_name LIKE '%phone%' OR column_name LIKE '%nick%'
        OR column_name LIKE '%password%' OR column_name LIKE '%icon%' OR column_name LIKE '%ip%'
        OR column_name LIKE '%content%');
SELECT CONCAT('3.4-queryable-rows=', (SELECT COUNT(*) FROM v_ai_product_overview)) AS r;
-- ---------------------------------------------------------------------------
-- 4. 回滚（保持注释态；要回滚时整段放开，顺序与 §2 相反）
-- ---------------------------------------------------------------------------
-- DROP VIEW IF EXISTS `v_ai_comment_aspect`;
-- DROP VIEW IF EXISTS `v_ai_product_overview`;
