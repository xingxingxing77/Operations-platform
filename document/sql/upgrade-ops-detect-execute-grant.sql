-- ============================================================================
-- upgrade-ops-detect-execute-grant.sql
-- C-P3 真实落库权限修复（2026-12-09）
-- 仅补齐 ops_writer@% 对 mall.ops_detect_upsert_incident 的 EXECUTE。
-- 不重写、不收敛、不扩大任何其他授权。
-- 2026-12-10 续修：ops_writer 已可进入过程，但 SQL SECURITY DEFINER 过程仍以
-- ops_definer@% 身份执行；经 owner 明确批准，再补该定义者对同一过程的 EXECUTE。
-- 本次现库只执行下方第二条 GRANT，第一条是已执行的历史修复，保留作完整升级记录。
-- ============================================================================

GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_writer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_definer'@'%';

-- 回滚：
-- REVOKE EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident FROM 'ops_writer'@'%';
-- REVOKE EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident FROM 'ops_definer'@'%';

-- 2026-12-10 经 owner 明确批准，仅补定义者执行该过程时缺失的三组列级权限。
-- 不授予整表写权限，不授予 DELETE、DDL、库级权限或其它账号权限。
GRANT INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source)
  ON mall.ops_incident TO 'ops_definer'@'%';
GRANT UPDATE (last_seen_at, detect_count)
  ON mall.ops_incident TO 'ops_definer'@'%';
GRANT INSERT (incident_id, source_type, reference_id, payload, observed_at, collected_by)
  ON mall.ops_incident_evidence TO 'ops_definer'@'%';

-- 本次三项列级授权回滚（逐条执行）：
-- REVOKE INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source)
--   ON mall.ops_incident FROM 'ops_definer'@'%';
-- REVOKE UPDATE (last_seen_at, detect_count)
--   ON mall.ops_incident FROM 'ops_definer'@'%';
-- REVOKE INSERT (incident_id, source_type, reference_id, payload, observed_at, collected_by)
--   ON mall.ops_incident_evidence FROM 'ops_definer'@'%';
