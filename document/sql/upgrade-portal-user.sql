-- =====================================================================
-- MallOps R2① · portal 运行时连库账号最小权限化（非 root）
--   账号：mall_portal@'%'
--   DML：全部业务表（83 张）+ portal 自身确需写的 6 张 ops 表：
--        ops_audit_event, ops_fault_injection, ops_reconcile_receipt, ops_trade_event,
--        ops_trade_fact, ops_message_attempt（后两张 = L1b/L1d，只 SELECT/INSERT）
--   其余 ops 表（11 张）零授权：
--        ops_diagnosis_event, ops_diagnosis_run, ops_incident, ops_incident_evidence, ops_repair_execution,
--        ops_repair_plan, ops_workflow_run, ops_workflow_step, ops_detect_cursor,
--        ops_observation_snapshot, ops_job_heartbeat
--   过程：EXECUTE ON PROCEDURE `mall`.`ops_lock_execution_auth`（portal reconcile 的授权锁）
--   零 DDL / 零 GRANT OPTION
--   生成依据：本机 cm-mysql 的 information_schema（95 张表 / 业务 83 / ops 12）
-- 幂等：DROP USER + CREATE USER（重跑即净身重建；口令同一枚由调用方注入）
--   ⚠️ 与 upgrade-ops-user.sql 的 `CREATE USER IF NOT EXISTS` 不同：本账号是一次性新建的最小权限号，
--      重跑要能清掉上一版可能留下的宽泛授权，所以用 DROP+CREATE（⛔ 在跑的服务重启后即恢复）
-- ⚠️ 新增业务表后要重跑本脚本（表级授权不会自动跟随）
-- 🔴 D92：执行前必须先做备份（local-backup.sh exit 0），语句先登记 docs/database/schema-changes.md
-- =====================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;

-- 替换点：口令由调用方注入（⛔ 本文件不写真实值）
SET @portal_pwd = '<运行时注入>';   -- ← 替换点 1/1

DELIMITER $$
DROP PROCEDURE IF EXISTS `portal_preflight_tmp`$$
CREATE PROCEDURE `portal_preflight_tmp`()
BEGIN
  -- 口令占位未替换 ⇒ 当场中止（与 upgrade-ops-user.sql §0 同口径；⛔ 引用哨兵字面量之外的值）
  IF @portal_pwd IS NULL OR @portal_pwd LIKE '<%>' THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'portal 口令占位未替换，拒绝建号';
  END IF;
END$$
DELIMITER ;

CALL `portal_preflight_tmp`();

DROP USER IF EXISTS 'mall_portal'@'%';
SET @sql = CONCAT("CREATE USER 'mall_portal'@'%' IDENTIFIED BY '", @portal_pwd, "'");
PREPARE st FROM @sql; EXECUTE st; DEALLOCATE PREPARE st;

-- DB 级 DML 不能排除 ops_*（MySQL 无负授权）⇒ 逐表 GRANT；下面 83+4 张表 = 全部业务表 + portal 读写面
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_help` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_help_category` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_member_report` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_prefrence_area` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_prefrence_area_product_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_subject` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_subject_category` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_subject_comment` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_subject_product_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_topic` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_topic_category` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`cms_topic_comment` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_cart_item` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_company_address` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_order` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_order_item` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_order_operate_history` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_order_return_apply` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_order_return_reason` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_order_setting` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_seckill_purchase` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`oms_seckill_stock_audit` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_album` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_album_pic` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_brand` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_comment` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_comment_ai_aspect` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_comment_ai_fail_log` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_comment_replay` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_es_sync_fail_log` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_feight_template` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_member_price` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_attribute` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_attribute_category` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_attribute_value` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_category` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_category_attribute_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_full_reduction` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_ladder` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_operate_log` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_product_vertify_record` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`pms_sku_stock` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_coupon` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_coupon_history` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_coupon_product_category_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_coupon_product_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_flash_promotion` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_flash_promotion_log` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_flash_promotion_product_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_flash_promotion_session` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_home_advertise` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_home_brand` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_home_new_product` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_home_recommend_product` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`sms_home_recommend_subject` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_admin` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_admin_login_log` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_admin_permission_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_admin_role_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_growth_change_history` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_integration_change_history` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_integration_consume_setting` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_ai_preference` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_level` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_login_log` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_member_tag_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_product_category_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_receive_address` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_rule_setting` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_statistics_info` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_tag` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_member_task` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_menu` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_permission` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_resource` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_resource_category` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_risk_event` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_role` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_role_menu_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_role_permission_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ums_role_resource_relation` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ops_audit_event` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ops_fault_injection` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ops_reconcile_receipt` TO 'mall_portal'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mall`.`ops_trade_event` TO 'mall_portal'@'%';
-- L1b/L1d（2026-10-24）：业务事实与消息尝试的唯一写入者是门户业务进程。
--   只给 SELECT/INSERT：事实表只增不改，重复键由代码按幂等吞掉（⛔ 不开 UPDATE，避免"改写已发生的事实"）。
GRANT SELECT, INSERT ON `mall`.`ops_trade_fact` TO 'mall_portal'@'%';
GRANT SELECT, INSERT ON `mall`.`ops_message_attempt` TO 'mall_portal'@'%';
-- L1c（2026-10-25）：门户 MQ 消费端起新 trace，并用关系行关联生产端 trace；只增不改。
GRANT SELECT, INSERT ON `mall`.`ops_trace_link` TO 'mall_portal'@'%';

GRANT EXECUTE ON PROCEDURE `mall`.`ops_lock_execution_auth` TO 'mall_portal'@'%';

DROP PROCEDURE IF EXISTS `portal_preflight_tmp`;

-- 后置断言：不出现 ALL PRIVILEGES / GRANT OPTION
SELECT COUNT(*) AS bad_grants FROM information_schema.user_privileges
 WHERE grantee = "'mall_portal'@'%'" AND privilege_type IN ('ALL PRIVILEGES','GRANT OPTION');
