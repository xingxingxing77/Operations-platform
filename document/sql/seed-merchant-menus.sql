-- B-MT7 商家后台菜单种子：ums_menu 里补 realm='merchant' 的 6 个入口，交给 GET /mall-merchant/merchant/menus 下发。
-- 幂等：每条按 (realm='merchant', name) 判重，重复执行不新增行；只 INSERT，不改存量 platform 行。
-- 名称与 02-前端设计方案.md §4.2（商家菜单）及 mall-admin-web/src/views/merchant/layout/MerchantLayout.vue 的 nameToPath 对齐。
INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '商家首页', 0, 1, 'merchantHome', 'home', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantHome');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '商品管理', 0, 2, 'merchantProduct', 'product', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantProduct');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '库存管理', 0, 3, 'merchantStock', 'stock', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantStock');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '子单管理', 0, 4, 'merchantOrder', 'order', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantOrder');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '售后管理', 0, 5, 'merchantAftersale', 'return', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantAftersale');

INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`, `realm`)
SELECT 0, NOW(), '店铺设置', 0, 6, 'merchantShop', 'shop', 0, 'merchant' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM `ums_menu` m WHERE m.`realm` = 'merchant' AND m.`name` = 'merchantShop');
