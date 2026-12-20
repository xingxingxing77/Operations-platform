-- B-MT9-1 子集：仅 ums_merchant 费率覆盖两列（供门户 IT 夹具使用；管理后台夹具由 upgrade-merchant-mt9-settlement.sql 一次带全）
-- 为什么门户也要：UmsMerchantMapper 的 Base_Column_List 已含 commission_rate/service_fee_rate，
-- 门户 IT 的 ums_merchant 若缺这两列会在登录/商品查询时报 Unknown column（B-MT9-6 全量回归现证）。
-- 只改列不加表，门户夹具 EXPECTED_TABLES=107 不变。

ALTER TABLE `ums_merchant`
  ADD COLUMN `commission_rate` decimal(6,4) NULL COMMENT '单商家佣金率覆盖；NULL=用全局默认',
  ADD COLUMN `service_fee_rate` decimal(6,4) NULL COMMENT '单商家服务费率覆盖；NULL=用全局默认';
