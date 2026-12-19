-- B-MT9-5 商家后台结算菜单种子：ums_menu 补 realm='merchant' 的 6 个结算入口，交给 GET /mall-merchant/merchant/menus 下发。
-- 幂等：每条按 (realm='merchant', name) 判重，重复执行不新增行；只 INSERT，不改存量 platform 行。
-- 名称与 方案/商家维度与多租户/04-MT9-结算佣金提现方案.md §12.1 及 mall-admin-web/src/views/merchant/layout/MerchantLayout.vue 的 nameToPath 对齐。
INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '结算总览', 0, 7, 'merchantSettlement', 'money', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantSettlement');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '余额流水', 0, 8, 'merchantSettlementLedger', 'log', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantSettlementLedger');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '子单结算明细', 0, 9, 'merchantSettlementDetail', 'order', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantSettlementDetail');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '提现管理', 0, 10, 'merchantWithdrawal', 'wallet', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantWithdrawal');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '月结单', 0, 11, 'merchantStatement', 'document', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantStatement');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '发票管理', 0, 12, 'merchantInvoice', 'tickets', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantInvoice');
