-- B-MT1：商家主数据与账号（ums_merchant / ums_merchant_user）+ 菜单 realm（ums_menu.realm）
-- 🔴 D92 四步执行：当场备份 → 本文件与 docs/database/schema-changes.md 先登记 → 执行 → 两栏验证
-- 口径依据：docs/decisions.md D120/D123、方案/商家维度与多租户/specs/接口清单与测试矩阵.md §2.1
-- 新表统一 utf8mb4/utf8mb4_unicode_ci；merchant_id=0 为平台自营、不建行（D120）。
CREATE TABLE IF NOT EXISTS `ums_merchant` (
  `id`             bigint(20)   NOT NULL AUTO_INCREMENT,
  `merchant_no`    varchar(32)  NOT NULL COMMENT '商家编号，对外展示',
  `name`           varchar(100) NOT NULL COMMENT '店铺名',
  `contact_name`   varchar(50)  NULL,
  `contact_phone`  varchar(32)  NULL,
  `status`         tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0待审核 1正常 2禁用',
  `settle_account` varchar(64)  NULL COMMENT '结算账户占位，第一版不用',
  `create_time`    datetime     NULL,
  `update_time`    datetime     NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_merchant_no` (`merchant_no`),
  KEY `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家（租户）主数据';

CREATE TABLE IF NOT EXISTS `ums_merchant_user` (
  `id`          bigint(20)  NOT NULL AUTO_INCREMENT,
  `merchant_id` bigint(20)  NOT NULL,
  `username`    varchar(64) NOT NULL,
  `password`    varchar(64) NOT NULL COMMENT 'BCrypt',
  `nick_name`   varchar(100) NULL,
  `role`        varchar(32) NOT NULL DEFAULT 'OWNER' COMMENT 'OWNER/OPERATOR',
  `status`      tinyint(1)  NOT NULL DEFAULT 1 COMMENT '0禁用 1启用',
  `create_time` datetime    NULL,
  `login_time`  datetime    NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`),
  KEY `idx_merchant` (`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家后台账号';

-- 平台/商家菜单共表分 realm 下发（前端 4 条裁定 1）；存量菜单默认归 platform，商家菜单行由后续批次种子写入。
ALTER TABLE `ums_menu`
  ADD COLUMN `realm` varchar(16) NOT NULL DEFAULT 'platform' COMMENT 'platform/merchant',
  ADD KEY `idx_realm_parent` (`realm`, `parent_id`);

-- 回滚（同样走 D92 四步）：
-- ALTER TABLE ums_menu DROP INDEX idx_realm_parent, DROP COLUMN realm;
-- DROP TABLE IF EXISTS ums_merchant_user;
-- DROP TABLE IF EXISTS ums_merchant;
