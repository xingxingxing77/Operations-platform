-- T-48①：退款前置「退货物流单号非空」门所需的两个列。
-- 背景：本仓 oms_order_return_apply 从来就没有 company/company_no（仓库建表 30 列、dev 库 information_schema 30 列、
-- 全仓代码 grep 0 命中，三处互证）——「本仓有 company_no」是上游 mall 项目较新表结构的转述，不成立。
-- 方案与判据形状见 docs/backend/t48-return-tracking-guard-design.md；台账见 docs/database/schema-changes.md 第 7 行。
--
-- 🔴 执行状态：**仅本机 dev 库 `mall` 已执行**（2026-09-24 00:1x，用户明确授权我方执行）；
--    生产/其他环境仍未执行，执行权归用户/DBA。
--
-- 口径：两列一律可空（历史行没有回程单号；「非空」是退款那一刻的业务约束，不是表约束）；
--       追加在**表尾**（不带 AFTER）⇒ MySQL 8.0 走 ALGORITHM=INSTANT，不重建表；
--       不加索引 / 不加唯一键 / 不加生成列 ⇒ 单行读后判空，无回滚窗口。
--
-- 前置核对（执行者必读）：
--   ① 两列都不存在：SELECT COUNT(*) FROM information_schema.columns
--      WHERE table_schema='<库>' AND table_name='oms_order_return_apply'
--        AND column_name IN ('company','company_no');   -- 期望 0
--   ② 记录执行前基线：SELECT COUNT(*), CHECKSUM TABLE oms_order_return_apply;
--   ③ MySQL ≥ 8.0.12（表尾追加可走 INSTANT）；本机实测 8.0.46。
--
-- 回滚（🔴 先回滚代码里的守卫与 selectRefundContext，再删列；顺序反了整条退款链路会抛 SQL 异常）：
--   ALTER TABLE oms_order_return_apply DROP COLUMN company_no, DROP COLUMN company;
--   删列前留底：SELECT id, company_no FROM oms_order_return_apply WHERE company_no IS NOT NULL;
ALTER TABLE `oms_order_return_apply`
    ADD COLUMN `company`    varchar(64) CHARACTER SET utf8 COLLATE utf8_general_ci NULL DEFAULT NULL
        COMMENT '退货快递公司（会员寄回时填）',
    ADD COLUMN `company_no` varchar(64) CHARACTER SET utf8 COLLATE utf8_general_ci NULL DEFAULT NULL
        COMMENT '退货物流单号（会员寄回时填；退款前必须非空）';
