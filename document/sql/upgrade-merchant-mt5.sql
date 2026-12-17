-- B-MT5：支付/售后/退款按子单（oms_order_return_apply 扩展 + 退款副作用失败账表）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：方案/商家维度与多租户/01-实施流程与批次.md §7 MT5、specs/金额分摊规格.md §5、
--          specs/接口清单与测试矩阵.md §2.4/§2.5/§2.6、docs/database/schema-changes.md B-MT0 草案 4/8。
-- 说明：document/sql/mall.sql 已同步新增列、索引、表与 21 条存量售后 INSERT 的默认值；
--       本脚本用于已存在的旧库。refund_request_no 允许 NULL（唯一索引允许多个 NULL）。
ALTER TABLE oms_order_return_apply
  ADD COLUMN sub_order_id     bigint(20)  NULL COMMENT 'oms_sub_order.id',
  ADD COLUMN merchant_id      bigint(20)  NOT NULL DEFAULT 0 COMMENT '商家归属快照，0=平台自营',
  ADD COLUMN order_item_id    bigint(20)  NULL COMMENT 'oms_order_item.id',
  ADD COLUMN return_quantity  int(11)     NOT NULL DEFAULT 1 COMMENT '本次退货数量',
  ADD COLUMN refund_request_no varchar(64) NULL COMMENT '业务退款请求幂等号；与售后单至少一个有值',
  ADD COLUMN appeal_time      datetime    NULL COMMENT '会员申诉时间',
  ADD COLUMN arbitrate_result varchar(16) NULL COMMENT '平台仲裁结果 APPROVE/REJECT',
  ADD KEY idx_sub_order (sub_order_id),
  ADD KEY idx_merchant_status (merchant_id, status),
  ADD KEY idx_order_item (order_item_id),
  ADD UNIQUE KEY uk_refund_request_no (refund_request_no);

CREATE TABLE IF NOT EXISTS `oms_refund_side_effect_fail_log` (
  `id`           bigint(20)   NOT NULL AUTO_INCREMENT,
  `apply_id`     bigint(20)   NOT NULL COMMENT 'oms_order_return_apply.id',
  `order_id`     bigint(20)   NOT NULL COMMENT '父单 id',
  `sub_order_id` bigint(20)   NULL COMMENT '子单 id（legacy 为 NULL）',
  `effect_type`  varchar(32)  NOT NULL COMMENT 'COUPON_RETURN/POINTS_RETURN/INTEGRATION_REVERSAL/GROWTH_REVERSAL',
  `status`       tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0待重试 1已重试成功 2放弃',
  `attempts`     int(11)      NOT NULL DEFAULT 1,
  `last_error`   varchar(500) NULL,
  `replay_time`  datetime     NULL,
  `create_time`  datetime     NOT NULL,
  `update_time`  datetime     NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_apply_effect` (`apply_id`, `effect_type`),
  KEY `idx_status_create` (`status`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='退款成功后优惠/积分/成长值副作用失败记录（可重试）';

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE oms_order_return_apply DROP INDEX uk_refund_request_no, DROP INDEX idx_order_item, DROP INDEX idx_merchant_status, DROP INDEX idx_sub_order, DROP COLUMN arbitrate_result, DROP COLUMN appeal_time, DROP COLUMN refund_request_no, DROP COLUMN return_quantity, DROP COLUMN order_item_id, DROP COLUMN merchant_id, DROP COLUMN sub_order_id;
-- DROP TABLE IF EXISTS oms_refund_side_effect_fail_log;
