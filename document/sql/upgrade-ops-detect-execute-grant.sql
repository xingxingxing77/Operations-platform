-- ============================================================================
-- upgrade-ops-detect-execute-grant.sql
-- C-P3 真实落库权限修复（2026-12-09）
-- 仅补齐 ops_writer@% 对 mall.ops_detect_upsert_incident 的 EXECUTE。
-- 不重写、不收敛、不扩大任何其他授权。
-- ============================================================================

GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_writer'@'%';

-- 回滚：
-- REVOKE EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident FROM 'ops_writer'@'%';
