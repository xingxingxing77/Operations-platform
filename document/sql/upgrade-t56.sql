-- ============================================================================
-- T-56 · 新建表 `ums_risk_event`（A6.1 风控事件面）
-- ============================================================================
-- 归属：A6.1 / FA4 风控面板
-- 形态来源：🟠 **代定待认可**（现证该表在 `document/sql/*.sql` 零命中、Java/XML 零引用（`docs/api/member-order.md:446`、`原 AI 前端设计 04a:18`）；列清单按 A6.1 的四道闸门与「秒杀拦截在本地规则引擎」这句反推；本轮按 D71 授权先落地，A5/A6.1 立项后如与判据冲突按那边的改）
-- 纪律：执行前必须全库备份（见 logs/2026-09-29-DDL执行轮-*）；🔴 本文件**不整份执行**——
--       §1 预检与 §3 验证只读，§2 是唯一有副作用的一段，§4 回滚保持注释态。
-- 现库口径：云机 dev 库 `mall`（MySQL 8.0.27）。新建表统一 utf8mb4（`docs/database/schema-changes.md` §建表/改表约定）。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 预检（只读；期望值写在行内注释里）
-- ---------------------------------------------------------------------------
SELECT CONCAT('1.1-exists(expect 0)=', COUNT(*)) AS r FROM information_schema.tables
 WHERE table_schema='mall' AND table_name='ums_risk_event';
-- ---------------------------------------------------------------------------
-- 2. 变更（🔴 唯一有副作用的一段）
-- ---------------------------------------------------------------------------
CREATE TABLE `ums_risk_event` (
  `id`          bigint(20)  NOT NULL AUTO_INCREMENT,
  `event_type`  varchar(32) NOT NULL                COMMENT '事件类型 seckill|order|login|ai_text2sql|ai_query',
  `member_id`   bigint(20)  NULL DEFAULT NULL       COMMENT '命中会员；匿名事件为 NULL',
  `order_id`    bigint(20)  NULL DEFAULT NULL       COMMENT '关联订单 id（可空）',
  `product_id`  bigint(20)  NULL DEFAULT NULL       COMMENT '关联商品 id（秒杀类事件用）',
  `source`      varchar(32) NOT NULL                COMMENT '来源面 portal|admin|gateway|mall-ai',
  `risk_level`  int(11)     NOT NULL DEFAULT 0      COMMENT '风险级 0观察 1中 2高',
  `action`      varchar(32) NOT NULL DEFAULT 'observe' COMMENT '处置 observe|block|degrade|manual',
  `detail`      json        NULL DEFAULT NULL       COMMENT '命中规则与上下文；🔴 白名单字段，禁入凭据与手机号',
  `create_time` datetime    NOT NULL                COMMENT '事件时间',
  `handled`     int(11)     NOT NULL DEFAULT 0      COMMENT '后台处理位 0未处理 1已处理',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_member_time` (`member_id`,`create_time`) USING BTREE,
  KEY `idx_type_time` (`event_type`,`create_time`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '风控事件（A6.1 闸门与后台风控面板的落库面）' ROW_FORMAT = DYNAMIC;
-- ---------------------------------------------------------------------------
-- 3. 验证（只读；每条都带期望值，🔴 空集一律写成 COUNT 形式——批内现证 `--table` 批模式下空集什么都不印）
-- ---------------------------------------------------------------------------
SELECT CONCAT('3.1-col-count(expect 11)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='ums_risk_event';
SELECT CONCAT('3.2-indexes(expect 3)=', COUNT(DISTINCT index_name)) AS r FROM information_schema.statistics
 WHERE table_schema='mall' AND table_name='ums_risk_event';
-- 3.3 🔴 阴性对照「没有手机号/密码/身份证这类列」：期望 0
SELECT CONCAT('3.3-no-credential-cols(expect 0)=', COUNT(*)) AS r FROM information_schema.columns
 WHERE table_schema='mall' AND table_name='ums_risk_event'
   AND (column_name LIKE '%phone%' OR column_name LIKE '%password%' OR column_name LIKE '%id_card%'
        OR column_name LIKE '%token%' OR column_name LIKE '%secret%');
-- ---------------------------------------------------------------------------
-- 4. 回滚（保持注释态；要回滚时整段放开，顺序与 §2 相反）
-- ---------------------------------------------------------------------------
-- DROP TABLE IF EXISTS `ums_risk_event`;
