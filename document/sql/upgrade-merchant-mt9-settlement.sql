-- B-MT9-1：结算/佣金/提现 9 张结算表 + ums_merchant 费率覆盖两列
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：方案/商家维度与多租户/04-MT9-结算佣金提现方案.md §5/§7；新表统一 utf8mb4/utf8mb4_unicode_ci。

CREATE TABLE IF NOT EXISTS `oms_settlement_config` (
  `id`                     bigint(20)    NOT NULL,
  `default_commission_rate` decimal(6,4) NOT NULL DEFAULT 0.0000 COMMENT '全局默认佣金率（0.0500=5%）',
  `default_service_fee_rate` decimal(6,4) NOT NULL DEFAULT 0.0000 COMMENT '全局默认平台服务费率',
  `min_withdrawal_amount`  decimal(12,2) NOT NULL DEFAULT 1.00 COMMENT '最低提现金额',
  `configured`             tinyint(1)    NOT NULL DEFAULT 0 COMMENT '0=未显式配置费率（不结算） 1=已配置',
  `settle_cursor`          bigint(20)    NOT NULL DEFAULT 0 COMMENT '结算扫描游标 oms_sub_order.id',
  `reversal_cursor`        bigint(20)    NOT NULL DEFAULT 0 COMMENT '冲减扫描游标 oms_order_return_apply.id',
  `updated_by`             varchar(64)   NULL,
  `create_time`            datetime      NOT NULL,
  `update_time`            datetime      NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='全局结算配置（单行 id=1）';

ALTER TABLE `ums_merchant`
  ADD COLUMN `commission_rate` decimal(6,4) NULL COMMENT '单商家佣金率覆盖；NULL=用全局默认',
  ADD COLUMN `service_fee_rate` decimal(6,4) NULL COMMENT '单商家服务费率覆盖；NULL=用全局默认';

CREATE TABLE IF NOT EXISTS `oms_merchant_rate_log` (
  `id`             bigint(20)    NOT NULL AUTO_INCREMENT,
  `merchant_id`    bigint(20)    NOT NULL COMMENT '0=全局默认',
  `commission_rate` decimal(6,4) NOT NULL COMMENT '变更后的生效佣金率',
  `service_fee_rate` decimal(6,4) NOT NULL COMMENT '变更后的生效服务费率',
  `operator`       varchar(64)   NOT NULL COMMENT '平台管理员账号',
  `remark`         varchar(255)  NULL,
  `create_time`    datetime      NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_merchant_time` (`merchant_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家结算费率变更记录';

CREATE TABLE IF NOT EXISTS `oms_merchant_settlement` (
  `id`                      bigint(20)    NOT NULL AUTO_INCREMENT,
  `sub_order_id`            bigint(20)    NOT NULL COMMENT 'oms_sub_order.id',
  `parent_order_id`         bigint(20)    NOT NULL,
  `merchant_id`             bigint(20)    NOT NULL,
  `merchant_gross_amount`   decimal(12,2) NOT NULL COMMENT '结算时商家应得（已扣结算前退款）',
  `goods_base_amount`       decimal(12,2) NOT NULL COMMENT '结算时计佣基数=商品额-促销（已扣结算前退款商品部分）',
  `commission_rate`         decimal(6,4)  NOT NULL,
  `commission_amount`       decimal(12,2) NOT NULL,
  `service_fee_rate`        decimal(6,4)  NOT NULL,
  `service_fee_amount`      decimal(12,2) NOT NULL,
  `settled_amount`          decimal(12,2) NOT NULL COMMENT '入账净额=gross-commission-service_fee',
  `reversed_gross_amount`   decimal(12,2) NOT NULL DEFAULT 0.00,
  `reversed_commission_amount` decimal(12,2) NOT NULL DEFAULT 0.00,
  `reversed_service_fee_amount` decimal(12,2) NOT NULL DEFAULT 0.00,
  `reversed_net_amount`     decimal(12,2) NOT NULL DEFAULT 0.00,
  `status`                  tinyint(1)    NOT NULL DEFAULT 1 COMMENT '1已结算 2已全额冲回 3无可结算金额',
  `settled_at`              datetime      NOT NULL,
  `create_time`             datetime      NOT NULL,
  `update_time`             datetime      NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sub_order` (`sub_order_id`),
  KEY `idx_merchant_time` (`merchant_id`, `settled_at`),
  KEY `idx_parent` (`parent_order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='子单结算记录';

CREATE TABLE IF NOT EXISTS `oms_merchant_settlement_adjust` (
  `id`                        bigint(20)    NOT NULL AUTO_INCREMENT,
  `settlement_id`             bigint(20)    NOT NULL,
  `sub_order_id`              bigint(20)    NOT NULL,
  `merchant_id`               bigint(20)    NOT NULL,
  `return_apply_id`           bigint(20)    NOT NULL COMMENT 'oms_order_return_apply.id',
  `phase`                     varchar(16)   NOT NULL COMMENT 'PRE_SETTLE/POST_SETTLE',
  `refunded_buyer_amount`     decimal(12,2) NOT NULL,
  `reversed_platform_subsidy` decimal(12,2) NOT NULL,
  `reversed_freight_amount`   decimal(12,2) NOT NULL DEFAULT 0.00,
  `reversed_gross_amount`     decimal(12,2) NOT NULL,
  `reversed_goods_base_amount` decimal(12,2) NOT NULL,
  `reversed_commission_amount` decimal(12,2) NOT NULL DEFAULT 0.00,
  `reversed_service_fee_amount` decimal(12,2) NOT NULL DEFAULT 0.00,
  `net_reversal_amount`       decimal(12,2) NOT NULL DEFAULT 0.00,
  `create_time`               datetime      NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_return_apply` (`return_apply_id`),
  KEY `idx_settlement` (`settlement_id`),
  KEY `idx_merchant_time` (`merchant_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='子单结算退款冲减明细';

CREATE TABLE IF NOT EXISTS `oms_merchant_balance` (
  `merchant_id`             bigint(20)    NOT NULL,
  `available_amount`        decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '可提现余额；可为负=欠款',
  `frozen_amount`           decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '提现冻结中',
  `total_settled_amount`    decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '累计结算入账净额',
  `total_reversed_amount`   decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '累计退款冲减净额',
  `total_withdrawn_amount`  decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '累计已打款',
  `create_time`             datetime      NOT NULL,
  `update_time`             datetime      NOT NULL,
  PRIMARY KEY (`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家余额账户';

CREATE TABLE IF NOT EXISTS `oms_merchant_balance_ledger` (
  `id`                 bigint(20)    NOT NULL AUTO_INCREMENT,
  `merchant_id`        bigint(20)    NOT NULL,
  `entry_type`         varchar(32)   NOT NULL COMMENT 'SETTLE/REFUND_REVERSAL/WITHDRAW_APPLY/WITHDRAW_CANCEL/WITHDRAW_REJECT/WITHDRAW_PAYOUT',
  `biz_no`             varchar(128)  NOT NULL COMMENT '业务幂等号',
  `sub_order_id`       bigint(20)    NULL,
  `return_apply_id`    bigint(20)    NULL,
  `withdrawal_id`      bigint(20)    NULL,
  `amount`             decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '可用余额变动（有符号）',
  `frozen_change`      decimal(14,2) NOT NULL DEFAULT 0.00 COMMENT '冻结余额变动（有符号）',
  `available_after`    decimal(14,2) NOT NULL,
  `frozen_after`       decimal(14,2) NOT NULL,
  `gross_amount`       decimal(12,2) NULL,
  `commission_amount`  decimal(12,2) NULL,
  `service_fee_amount` decimal(12,2) NULL,
  `remark`             varchar(255)  NULL,
  `create_time`        datetime      NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_biz_no` (`biz_no`),
  KEY `idx_merchant_time` (`merchant_id`, `create_time`),
  KEY `idx_sub_order` (`sub_order_id`),
  KEY `idx_return_apply` (`return_apply_id`),
  KEY `idx_withdrawal` (`withdrawal_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家余额变动流水（不可变账本）';

CREATE TABLE IF NOT EXISTS `oms_merchant_withdrawal` (
  `id`               bigint(20)    NOT NULL AUTO_INCREMENT,
  `withdrawal_no`    varchar(64)   NOT NULL,
  `merchant_id`      bigint(20)    NOT NULL,
  `amount`           decimal(12,2) NOT NULL,
  `status`           tinyint(1)    NOT NULL DEFAULT 0 COMMENT '0待审核 1审核通过待打款 2已打款 3已拒绝 4已取消',
  `request_no`       varchar(64)   NULL COMMENT '商家幂等请求号',
  `apply_remark`     varchar(255)  NULL,
  `review_by`        varchar(64)   NULL,
  `review_time`      datetime      NULL,
  `review_remark`    varchar(255)  NULL,
  `payout_channel`   varchar(32)   NULL COMMENT 'offline/local',
  `payout_trade_no`  varchar(64)   NULL,
  `payout_voucher`   varchar(255)  NULL,
  `payout_by`        varchar(64)   NULL,
  `payout_time`      datetime      NULL,
  `last_error`       varchar(255)  NULL,
  `create_time`      datetime      NOT NULL,
  `update_time`      datetime      NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_withdrawal_no` (`withdrawal_no`),
  UNIQUE KEY `uk_merchant_request` (`merchant_id`, `request_no`),
  KEY `idx_merchant_time` (`merchant_id`, `create_time`),
  KEY `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家提现申请';

CREATE TABLE IF NOT EXISTS `oms_merchant_statement` (
  `id`                        bigint(20)    NOT NULL AUTO_INCREMENT,
  `merchant_id`               bigint(20)    NOT NULL,
  `statement_month`           char(7)       NOT NULL COMMENT 'YYYY-MM',
  `opening_available`         decimal(14,2) NOT NULL,
  `opening_frozen`            decimal(14,2) NOT NULL,
  `settled_gross`             decimal(12,2) NOT NULL,
  `settled_commission`        decimal(12,2) NOT NULL,
  `settled_service_fee`       decimal(12,2) NOT NULL,
  `settled_net`               decimal(12,2) NOT NULL,
  `refund_reversal_gross`     decimal(12,2) NOT NULL,
  `refund_reversal_commission` decimal(12,2) NOT NULL,
  `refund_reversal_service_fee` decimal(12,2) NOT NULL,
  `refund_reversal_net`       decimal(12,2) NOT NULL,
  `withdrawal_amount`         decimal(12,2) NOT NULL,
  `withdrawal_count`          int(11)       NOT NULL,
  `net_service_charge`        decimal(12,2) NOT NULL COMMENT '当月净佣金+服务费（开票依据，可为负）',
  `closing_available`         decimal(14,2) NOT NULL,
  `closing_frozen`            decimal(14,2) NOT NULL,
  `generated_at`              datetime      NOT NULL,
  `create_time`               datetime      NOT NULL,
  `update_time`               datetime      NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_merchant_month` (`merchant_id`, `statement_month`),
  KEY `idx_month` (`statement_month`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家月结单快照';

CREATE TABLE IF NOT EXISTS `oms_merchant_invoice` (
  `id`               bigint(20)    NOT NULL AUTO_INCREMENT,
  `invoice_no`       varchar(64)   NOT NULL COMMENT '申请单号',
  `merchant_id`      bigint(20)    NOT NULL,
  `statement_id`     bigint(20)    NOT NULL,
  `statement_month`  char(7)       NOT NULL,
  `invoice_type`     varchar(32)   NOT NULL DEFAULT 'COMMISSION_SERVICE_FEE',
  `amount`           decimal(12,2) NOT NULL,
  `title`            varchar(200)  NOT NULL,
  `tax_no`           varchar(64)   NULL,
  `status`           tinyint(1)    NOT NULL DEFAULT 0 COMMENT '0待开票 1已开票 2已拒绝',
  `invoice_code`     varchar(64)   NULL,
  `invoice_number`   varchar(64)   NULL,
  `invoice_file_url` varchar(500)  NULL,
  `apply_time`       datetime      NOT NULL,
  `handle_by`        varchar(64)   NULL,
  `handle_time`      datetime      NULL,
  `handle_remark`    varchar(255)  NULL,
  `create_time`      datetime      NOT NULL,
  `update_time`      datetime      NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_invoice_no` (`invoice_no`),
  KEY `idx_merchant_status` (`merchant_id`, `status`),
  KEY `idx_statement` (`statement_id`),
  KEY `idx_month` (`statement_month`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家佣金/服务费发票申请与登记';

-- 回滚（按 D92 四步；先回退代码）：
-- DROP TABLE IF EXISTS oms_merchant_invoice;
-- DROP TABLE IF EXISTS oms_merchant_statement;
-- DROP TABLE IF EXISTS oms_merchant_withdrawal;
-- DROP TABLE IF EXISTS oms_merchant_balance_ledger;
-- DROP TABLE IF EXISTS oms_merchant_balance;
-- DROP TABLE IF EXISTS oms_merchant_settlement_adjust;
-- DROP TABLE IF EXISTS oms_merchant_settlement;
-- DROP TABLE IF EXISTS oms_merchant_rate_log;
-- DROP TABLE IF EXISTS oms_settlement_config;
-- ALTER TABLE ums_merchant DROP COLUMN service_fee_rate, DROP COLUMN commission_rate;
