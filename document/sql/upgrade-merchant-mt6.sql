-- B-MT6：商家操作审计日志（谁 / 哪个商家 / 什么动作 / 对象 id）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：方案/商家维度与多租户/01-实施流程与批次.md §8 MT6、
--          specs/接口清单与测试矩阵.md A6-01（GET /admin/merchant/audit）。
-- 说明：只新增一张表，不改存量表；操作人/商家只取商家令牌建立的 MerchantContext，不采信请求参数。
CREATE TABLE IF NOT EXISTS `ums_merchant_audit_log` (
  `id`                bigint(20)   NOT NULL AUTO_INCREMENT,
  `merchant_id`       bigint(20)   NOT NULL COMMENT '商家 id（令牌上下文）',
  `operator_user_id`  bigint(20)   NOT NULL COMMENT 'ums_merchant_user.id',
  `operator_username` varchar(64)  NOT NULL COMMENT '操作人账号',
  `action`            varchar(128) NOT NULL COMMENT '动作：控制器#方法，如 MerchantProductController#update',
  `target_id`         varchar(255) NULL COMMENT '对象 id：路径变量或批量 ids（截断）',
  `http_status`       int(11)      NOT NULL COMMENT '请求最终 HTTP 状态（200=成功）',
  `create_time`       datetime     NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_merchant_create` (`merchant_id`, `create_time`),
  KEY `idx_create` (`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家面写操作审计日志';

-- 回滚（同样走 D92 四步）：
-- DROP TABLE IF EXISTS ums_merchant_audit_log;
