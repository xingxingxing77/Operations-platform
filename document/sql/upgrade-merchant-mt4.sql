-- B-MT4：下单拆单与子单履约（新表 oms_sub_order + oms_order_item.sub_order_id）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：方案/商家维度与多租户/01-实施流程与批次.md §6 MT4、00-方案总览.md §6.1、
--          specs/金额分摊规格.md §2/§3/§4、specs/状态投影规格.md §1~§4。
-- 说明：document/sql/mall.sql 已同步建表、改表与 94 条存量 oms_order_item INSERT 的 sub_order_id=NULL；
--       本脚本用于已存在的旧库。子单是父单按商家拆出的履约/退款单位，legacy=0 为新订单子单。
CREATE TABLE IF NOT EXISTS `oms_sub_order` (
  `id`                bigint(20)   NOT NULL AUTO_INCREMENT,
  `parent_order_id`   bigint(20)   NOT NULL COMMENT '父单 oms_order.id',
  `sub_order_sn`      varchar(64)  NOT NULL COMMENT '子单号',
  `merchant_id`       bigint(20)   NOT NULL DEFAULT 0 COMMENT '0=平台自营',
  `status`            tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0待付款 1待发货 2已发货 3已完成 4已关闭 5无效',
  `total_amount`      decimal(10,2) NULL COMMENT '商品额',
  `pay_amount`        decimal(10,2) NULL COMMENT '实付：商品额+运费-促销-券-积分',
  `freight_amount`    decimal(10,2) NULL,
  `promotion_amount`  decimal(10,2) NULL,
  `coupon_amount`     decimal(10,2) NULL,
  `integration_amount` decimal(10,2) NULL,
  `discount_amount`   decimal(10,2) NULL DEFAULT 0,
  `refund_status`     tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0无 1处理中 2部分退 3全部退 4拒绝（投影，真源是售后单）',
  `receiver_name`     varchar(100) NULL,
  `receiver_phone`    varchar(32)  NULL,
  `receiver_province` varchar(32)  NULL,
  `receiver_city`     varchar(32)  NULL,
  `receiver_region`   varchar(32)  NULL,
  `receiver_detail_address` varchar(200) NULL,
  `delivery_company`  varchar(64)  NULL,
  `delivery_sn`       varchar(64)  NULL,
  `delivery_time`     datetime     NULL,
  `receive_time`      datetime     NULL,
  `comment_time`      datetime     NULL,
  `close_time`        datetime     NULL,
  `auto_confirm_day`  int(11)      NULL,
  `legacy`            tinyint(1)   NOT NULL DEFAULT 0 COMMENT '1=存量订单回填生成的子单',
  `create_time`       datetime     NULL,
  `update_time`       datetime     NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sub_order_sn` (`sub_order_sn`),
  UNIQUE KEY `uk_parent_merchant` (`parent_order_id`, `merchant_id`),
  KEY `idx_merchant_status` (`merchant_id`, `status`),
  KEY `idx_parent` (`parent_order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家子单：履约/退款单位';

ALTER TABLE oms_order_item
  ADD COLUMN sub_order_id bigint(20) NULL COMMENT 'oms_sub_order.id；存量回填前可为 NULL' AFTER product_attr,
  ADD KEY idx_sub_order (sub_order_id);

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE oms_order_item DROP INDEX idx_sub_order, DROP COLUMN sub_order_id;
-- DROP TABLE IF EXISTS oms_sub_order;
