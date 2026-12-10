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
