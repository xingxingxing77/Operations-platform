-- B-MT7 联调现证补授权（本机原生库 mall）：门户账号 mall_portal 在 B-MT1~B-MT5 新表落地后没补授权，
-- 表现为门户商品详情/搜索结果读 ums_merchant 报 SELECT command denied，下单写 oms_sub_order 同样会被拒。
-- 只补门户实际用到的三张表：ums_merchant 只读（展示店名），两张交易表按既有惯例给增删改查。
GRANT SELECT ON `mall`.`ums_merchant` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_sub_order` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_refund_side_effect_fail_log` TO 'mall_portal'@'%';
FLUSH PRIVILEGES;
