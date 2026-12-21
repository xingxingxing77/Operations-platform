-- ============================================================================
-- upgrade-ops-l1bd-facts.sql
-- 补课线 L1b/L1d/L1f（2026-10-24）：业务事实、消息逐次尝试、中间件观察快照
--
-- 三张表的分工（⛔ 不合并，三者的写入者与保留期都不同）：
--   ops_trade_fact           业务阶段事实（Java 业务事务内写；L1b）
--   ops_message_attempt      MQ 生产/消费的**逐次尝试**证据（Java 生产/消费端写；L1d）
--   ops_observation_snapshot 中间件只读观察快照（mall-ai 采集器写；L1f）
--
-- 口径（与 原接口契约 04 §I、原诊断工作流 05 §11 同源）：
--   ① 事实与业务写同事务：Java 侧写失败 ⇒ 业务回滚（⛔ 不学"旁账放行"那一族）。
--   ② 消息尝试只证「本次尝试发生过什么」：publish_start ≠ 已投递，ack_sent ≠ broker 已持久确认；
--      没有观测到的阶段一律 state=unknown，⛔ 由聚合计数推造成功。
--   ③ 观察快照必须能区分「真实零值」与「未接入/无权限/超时」：completeness + error_code 两列承载，
--      metrics 为 NULL 才是未知，⛔ 用 0 冒充。
--   ④ 主键/唯一键只服务幂等：事实按 fact_key、消息按 attempt_id、观察按 observation_id。
--
-- 前置核对（执行者必读）：
--   SELECT COUNT(*) FROM information_schema.tables
--    WHERE table_schema='mall' AND table_name IN
--          ('ops_trade_fact','ops_message_attempt','ops_observation_snapshot');   -- 期望 0
--
-- 执行口径：D92 四步（备份 → 登记 → 双栏验证 → 删临时备份件）。
-- 回滚（逆序，先摘代码开关再删表）：
--   DROP TABLE IF EXISTS ops_observation_snapshot;
--   DROP TABLE IF EXISTS ops_message_attempt;
--   DROP TABLE IF EXISTS ops_trade_fact;
--   REVOKE ...（见文件末 §4）
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

-- ----------------------------
-- L1b · ops_trade_fact — 业务阶段事实
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_trade_fact` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `fact_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '幂等键：<stage_code>:<object_type>:<object_id|->:<source_event_id>；同键重放不新增行',
  `stage_code` VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '阶段编码：submit/stock_reserve/coupon_hold/payment_posted/... 注册表见 mall-ai/app/ops_stages.py',
  `stage_version` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'v1'
      COMMENT '阶段定义版本；改判定口径要升它',
  `flow_kind` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'normal'
      COMMENT 'normal / seckill',
  `object_type` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'order / seckill_goods / return_apply / payment_attempt',
  `object_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '对象主键的字符串形态；下单前拒绝等无订单阶段用它，⛔ 不伪造 order_id',
  `order_id` BIGINT UNSIGNED NULL COMMENT 'oms_order.id；落单后才写',
  `order_sn` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `correlation_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '一次业务流程的关联键（如幂等键/回调单号）；与 order_id 不是同一层',
  `run_id` BIGINT UNSIGNED NULL COMMENT 'ops_diagnosis_run.id；诊断触发的事实才写',
  `state` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'succeeded / failed / rejected / unknown / not_applicable',
  `occurred_at` DATETIME(3) NULL COMMENT '业务事实发生时刻；源时钟不可用时为 NULL',
  `observed_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本方观察时刻',
  `committed_at` DATETIME(3) NULL COMMENT '写入提交时刻（调用方事务提交时由记录器补写；未知留 NULL）',
  `source_clock` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '源时钟标识：db / jvm / channel；用于解释倒挂',
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '写入来源：order-submit / pay-callback / pay-query / cancel-mq / admin-ship / ...',
  `source_event_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '来源事件的稳定 id（订单 id、回调单号、消息 id…）；与 stage 一起构成幂等键',
  `trace_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `schema_version` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'v1',
  `payload_redacted` JSON NULL COMMENT '脱敏后的阶段读数；⛔ 不放凭据/签名/完整支付报文',
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_trade_fact_key` (`fact_key`),
  KEY `idx_trade_fact_order` (`order_id`, `occurred_at`),
  KEY `idx_trade_fact_stage` (`stage_code`, `occurred_at`),
  KEY `idx_trade_fact_corr` (`correlation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='业务阶段事实（L1b）· 与业务事务同提交；只增不改';

-- ----------------------------
-- L1d · ops_message_attempt — MQ 逐次尝试证据
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_message_attempt` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `attempt_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '唯一：<message_id|->:<publish|delivery>:<attempt>:<stage>:<epoch_ms>',
  `message_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '逻辑消息 id（生产端写入 AMQP messageId；消费端读它）',
  `business_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '业务动作键（如 order:<id>）；重发/重投也沿用它',
  `event_type` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'order.cancel.delay / seckill.cancel.delay / ...',
  `stage` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'publish_start/publish_confirm/publish_return/delivery_start/business_commit/business_rollback/ack_sent/retry_scheduled/dlq_observed',
  `publish_attempt_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `delivery_attempt_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `parent_attempt_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '父子关联（重投/重试指向首次尝试）',
  `queue_name` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `exchange_name` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `routing_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `redelivered` TINYINT(1) NULL COMMENT 'AMQP redelivered 标志；未知留 NULL',
  `order_id` BIGINT UNSIGNED NULL,
  `correlation_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `trace_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `state` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'succeeded / failed / unknown',
  `reason` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT '失败原因或"为何是 unknown"（如 auto-ack:broker-confirm-not-observed）',
  `occurred_at` DATETIME(3) NOT NULL,
  `observed_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'producer / consumer / container',
  `payload_redacted` JSON NULL,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_message_attempt` (`attempt_id`),
  KEY `idx_message_attempt_order` (`order_id`, `occurred_at`),
  KEY `idx_message_attempt_msg` (`message_id`, `occurred_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MQ 逐次尝试证据（L1d）· 只增不改；ack_sent 不宣称 broker 已持久确认';

-- ----------------------------
-- L1f · ops_observation_snapshot — 中间件只读观察快照
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_observation_snapshot` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `observation_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '唯一：<source>:<object_type>:<object_id|->:<collector_version>:<observed_at epoch_ms>',
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'redis / rabbitmq / elasticsearch / mysql',
  `object_type` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT 'order / seckill_goods / queue / index',
  `object_id` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `order_id` BIGINT UNSIGNED NULL,
  `observed_at` DATETIME(3) NOT NULL,
  `freshness_seconds` INT NULL
      COMMENT '观察时刻与源数据更新时刻的差；源不提供更新时刻则 NULL',
  `completeness` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'complete / partial / unavailable / not_configured / not_applicable',
  `error_code` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
      COMMENT 'TIMEOUT / FORBIDDEN / NOT_CONFIGURED / PARSE_ERROR / ...；成功为 NULL',
  `error_message` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `metrics` JSON NULL COMMENT '来源专有的脱敏读数；⛔ 不放业务原文/凭据',
  `collector_version` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_observation_id` (`observation_id`),
  KEY `idx_obs_source` (`source`, `observed_at`),
  KEY `idx_obs_order` (`order_id`, `observed_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='中间件只读观察快照（L1f）· 未知与真实零值分开';

-- ----------------------------
-- 授权（与 upgrade-ops-user.sql 的 G-110~G-114 成对；本文件先于该账本执行也可幂等重跑）
--   reader：三张表都只读（诊断工具/API 用）
--   writer：只写观察快照（采集器）；⛔ 不写事实/消息——那两张的写入者必须是业务进程本身
-- ----------------------------
GRANT SELECT ON mall.ops_trade_fact TO 'ops_reader'@'%';
GRANT SELECT ON mall.ops_message_attempt TO 'ops_reader'@'%';
GRANT SELECT ON mall.ops_observation_snapshot TO 'ops_reader'@'%';
GRANT SELECT, INSERT ON mall.ops_observation_snapshot TO 'ops_writer'@'%';
GRANT SELECT ON mall.ops_trade_fact TO 'ops_writer_admin'@'%';
GRANT SELECT ON mall.ops_message_attempt TO 'ops_writer_admin'@'%';
GRANT SELECT ON mall.ops_observation_snapshot TO 'ops_writer_admin'@'%';

-- 后置：三表在位 + 授权行数（reader 3 / writer 2 / admin 3）
SELECT COUNT(*) AS three_tables_expected_3
  FROM information_schema.tables
 WHERE table_schema='mall' AND table_name IN
       ('ops_trade_fact','ops_message_attempt','ops_observation_snapshot');
SELECT GRANTEE, TABLE_NAME, PRIVILEGE_TYPE
  FROM information_schema.TABLE_PRIVILEGES
 WHERE table_schema='mall'
   AND table_name IN ('ops_trade_fact','ops_message_attempt','ops_observation_snapshot')
 ORDER BY GRANTEE, TABLE_NAME, PRIVILEGE_TYPE;
