-- ============================================================================
-- upgrade-ops-authz-converge.sql
-- Ops 四账号授权缺口收敛（2026-12-10）
--
-- 依据：.qoder-tmp/ops-authz-drift-audit-2026-12-10.md 第 7 节、第 8 节。
-- 范围：只执行 34 条已经批准的 GRANT，展开为 122 个列级权限和 18 个例程/
--       函数 EXECUTE，共 140 个项目。
--
-- 最小权限：
--   1) 只补当前实测缺失项，不先 REVOKE、不重置账号；
--   2) 列级 INSERT/UPDATE 不提升为整表写权；
--   3) 例程只给目标账号的 EXECUTE，不给库级、全局、DDL 或角色权限；
--   4) ops_reader 本批没有新增权限，保持只读。
--
-- 新建环境：标准目标集合仍由 upgrade-ops-user.sql 的对应 G-* 项覆盖。
-- 旧库收敛：按本文件顺序逐条执行 GRANT，每条执行后立即回读。
-- 旧版回归：仅在需要撤销本批时，按相反顺序执行下面各条 ROLLBACK；预期回到
--   102 条表权限、26 条列权限、4 条例程权限和 140 条缺口，业务数据不动。
-- ============================================================================

SET NAMES utf8mb4;
USE `mall`;

-- 01/34 ops_writer: ops_diagnosis_event INSERT
GRANT INSERT (agent_id, event_type, payload, run_id, seq, task_id)
  ON mall.ops_diagnosis_event TO 'ops_writer'@'%';
-- ROLLBACK 01
-- REVOKE INSERT (agent_id, event_type, payload, run_id, seq, task_id)
--   ON mall.ops_diagnosis_event FROM 'ops_writer'@'%';

-- 02/34 ops_writer: ops_diagnosis_run INSERT
GRANT INSERT (agents, diagnosis, hypotheses, incident_id, messages, missing_evidence, model_version, step_trace)
  ON mall.ops_diagnosis_run TO 'ops_writer'@'%';
-- ROLLBACK 02
-- REVOKE INSERT (agents, diagnosis, hypotheses, incident_id, messages, missing_evidence, model_version, step_trace)
--   ON mall.ops_diagnosis_run FROM 'ops_writer'@'%';

-- 03/34 ops_writer: ops_incident INSERT
GRANT INSERT (detected_at, fingerprint, incident_no, order_id, order_sn, severity, source, title, type)
  ON mall.ops_incident TO 'ops_writer'@'%';
-- ROLLBACK 03
-- REVOKE INSERT (detected_at, fingerprint, incident_no, order_id, order_sn, severity, source, title, type)
--   ON mall.ops_incident FROM 'ops_writer'@'%';

-- 04/34 ops_writer: ops_incident SELECT
GRANT SELECT (detect_count, fingerprint, status)
  ON mall.ops_incident TO 'ops_writer'@'%';
-- ROLLBACK 04
-- REVOKE SELECT (detect_count, fingerprint, status)
--   ON mall.ops_incident FROM 'ops_writer'@'%';

-- 05/34 ops_writer: ops_incident UPDATE
GRANT UPDATE (detect_count, last_seen_at)
  ON mall.ops_incident TO 'ops_writer'@'%';
-- ROLLBACK 05
-- REVOKE UPDATE (detect_count, last_seen_at)
--   ON mall.ops_incident FROM 'ops_writer'@'%';

-- 06/34 ops_writer: ops_workflow_run UPDATE
GRANT UPDATE (current_step, fence, finished_at, outcome_code, recovery_lease_until, recovery_owner, status)
  ON mall.ops_workflow_run TO 'ops_writer'@'%';
-- ROLLBACK 06
-- REVOKE UPDATE (current_step, fence, finished_at, outcome_code, recovery_lease_until, recovery_owner, status)
--   ON mall.ops_workflow_run FROM 'ops_writer'@'%';

-- 07/34 ops_writer: ops_workflow_step UPDATE
GRANT UPDATE (error_code, error_msg, execution_id, finished_at, outcome_code, plan_id, started_at, status, verify_result)
  ON mall.ops_workflow_step TO 'ops_writer'@'%';
-- ROLLBACK 07
-- REVOKE UPDATE (error_code, error_msg, execution_id, finished_at, outcome_code, plan_id, started_at, status, verify_result)
--   ON mall.ops_workflow_step FROM 'ops_writer'@'%';

-- 08/34 ops_writer: ops_budget_apply EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_budget_apply TO 'ops_writer'@'%';
-- ROLLBACK 08
-- REVOKE EXECUTE ON PROCEDURE mall.ops_budget_apply FROM 'ops_writer'@'%';

-- 09/34 ops_writer: ops_event_append EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_event_append TO 'ops_writer'@'%';
-- ROLLBACK 09
-- REVOKE EXECUTE ON PROCEDURE mall.ops_event_append FROM 'ops_writer'@'%';

-- 10/34 ops_writer: ops_run_append_evidence EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_run_append_evidence TO 'ops_writer'@'%';
-- ROLLBACK 10
-- REVOKE EXECUTE ON PROCEDURE mall.ops_run_append_evidence FROM 'ops_writer'@'%';

-- 11/34 ops_writer: ops_run_draft_plan EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_run_draft_plan TO 'ops_writer'@'%';
-- ROLLBACK 11
-- REVOKE EXECUTE ON PROCEDURE mall.ops_run_draft_plan FROM 'ops_writer'@'%';

-- 12/34 ops_writer: ops_run_lifecycle EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_run_lifecycle TO 'ops_writer'@'%';
-- ROLLBACK 12
-- REVOKE EXECUTE ON PROCEDURE mall.ops_run_lifecycle FROM 'ops_writer'@'%';

-- 13/34 ops_writer_admin: oms_order SELECT
GRANT SELECT (id, order_sn)
  ON mall.oms_order TO 'ops_writer_admin'@'%';
-- ROLLBACK 13
-- REVOKE SELECT (id, order_sn)
--   ON mall.oms_order FROM 'ops_writer_admin'@'%';

-- 14/34 ops_writer_admin: ops_diagnosis_run INSERT
GRANT INSERT (agents, convergence_deadline_at, diagnosis, hypotheses, incident_id, messages, missing_evidence, model_version, queue_deadline_at, step_trace, trace_id)
  ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%';
-- ROLLBACK 14
-- REVOKE INSERT (agents, convergence_deadline_at, diagnosis, hypotheses, incident_id, messages, missing_evidence, model_version, queue_deadline_at, step_trace, trace_id)
--   ON mall.ops_diagnosis_run FROM 'ops_writer_admin'@'%';

-- 15/34 ops_writer_admin: ops_incident INSERT
GRANT INSERT (detected_at, fingerprint, incident_no, order_id, order_sn, severity, source, title, type)
  ON mall.ops_incident TO 'ops_writer_admin'@'%';
-- ROLLBACK 15
-- REVOKE INSERT (detected_at, fingerprint, incident_no, order_id, order_sn, severity, source, title, type)
--   ON mall.ops_incident FROM 'ops_writer_admin'@'%';

-- 16/34 ops_writer_admin: ops_incident UPDATE
GRANT UPDATE (resolved_at, status)
  ON mall.ops_incident TO 'ops_writer_admin'@'%';
-- ROLLBACK 16
-- REVOKE UPDATE (resolved_at, status)
--   ON mall.ops_incident FROM 'ops_writer_admin'@'%';

-- 17/34 ops_writer_admin: ops_repair_execution INSERT
GRANT INSERT (action, idempotency_key, order_id, params_digest, params_snapshot, plan_id, plan_version, precheck_result, preconditions_snapshot)
  ON mall.ops_repair_execution TO 'ops_writer_admin'@'%';
-- ROLLBACK 17
-- REVOKE INSERT (action, idempotency_key, order_id, params_digest, params_snapshot, plan_id, plan_version, precheck_result, preconditions_snapshot)
--   ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%';

-- 18/34 ops_writer_admin: ops_repair_execution UPDATE
GRANT UPDATE (after_state, before_state, error_code, error_msg, fence, finished_at, outcome_code, precheck_result, recovery_lease_until, recovery_owner, status, verify_result)
  ON mall.ops_repair_execution TO 'ops_writer_admin'@'%';
-- ROLLBACK 18
-- REVOKE UPDATE (after_state, before_state, error_code, error_msg, fence, finished_at, outcome_code, precheck_result, recovery_lease_until, recovery_owner, status, verify_result)
--   ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%';

-- 19/34 ops_writer_admin: ops_approve_plan EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_approve_plan TO 'ops_writer_admin'@'%';
-- ROLLBACK 19
-- REVOKE EXECUTE ON PROCEDURE mall.ops_approve_plan FROM 'ops_writer_admin'@'%';

-- 20/34 ops_writer_admin: ops_plan_transition EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_plan_transition TO 'ops_writer_admin'@'%';
-- ROLLBACK 20
-- REVOKE EXECUTE ON PROCEDURE mall.ops_plan_transition FROM 'ops_writer_admin'@'%';

-- 21/34 ops_writer_admin: ops_request_cancel EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_request_cancel TO 'ops_writer_admin'@'%';
-- ROLLBACK 21
-- REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_writer_admin'@'%';

-- 22/34 ops_definer: ops_diagnosis_run UPDATE
GRANT UPDATE (agents, budget_currency, budget_limit, budget_overrun, budget_reserved, budget_settled, convergence_deadline_at, deadline_at, diagnosis, fence, finished_at, heartbeat_at, hypotheses, last_event_seq, lease_until, messages, missing_evidence, model_version, plan_generation_reason, plan_generation_status, queue_deadline_at, snapshot_version, started_at, status, step_trace, terminal_reason, worker_owner)
  ON mall.ops_diagnosis_run TO 'ops_definer'@'%';
-- ROLLBACK 22
-- REVOKE UPDATE (agents, budget_currency, budget_limit, budget_overrun, budget_reserved, budget_settled, convergence_deadline_at, deadline_at, diagnosis, fence, finished_at, heartbeat_at, hypotheses, last_event_seq, lease_until, messages, missing_evidence, model_version, plan_generation_reason, plan_generation_status, queue_deadline_at, snapshot_version, started_at, status, step_trace, terminal_reason, worker_owner)
--   ON mall.ops_diagnosis_run FROM 'ops_definer'@'%';

-- 23/34 ops_definer: ops_repair_execution UPDATE
GRANT UPDATE (fence)
  ON mall.ops_repair_execution TO 'ops_definer'@'%';
-- ROLLBACK 23
-- REVOKE UPDATE (fence)
--   ON mall.ops_repair_execution FROM 'ops_definer'@'%';

-- 24/34 ops_definer: ops_repair_plan UPDATE
GRANT UPDATE (approval_eligible, approved_at, approved_by, approved_command_digest, status)
  ON mall.ops_repair_plan TO 'ops_definer'@'%';
-- ROLLBACK 24
-- REVOKE UPDATE (approval_eligible, approved_at, approved_by, approved_command_digest, status)
--   ON mall.ops_repair_plan FROM 'ops_definer'@'%';

-- 25/34 ops_definer: ops_approve_plan EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_approve_plan TO 'ops_definer'@'%';
-- ROLLBACK 25
-- REVOKE EXECUTE ON PROCEDURE mall.ops_approve_plan FROM 'ops_definer'@'%';

-- 26/34 ops_definer: ops_budget_apply EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_budget_apply TO 'ops_definer'@'%';
-- ROLLBACK 26
-- REVOKE EXECUTE ON PROCEDURE mall.ops_budget_apply FROM 'ops_definer'@'%';

-- 27/34 ops_definer: ops_event_append EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_event_append TO 'ops_definer'@'%';
-- ROLLBACK 27
-- REVOKE EXECUTE ON PROCEDURE mall.ops_event_append FROM 'ops_definer'@'%';

-- 28/34 ops_definer: ops_lock_execution_auth EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_lock_execution_auth TO 'ops_definer'@'%';
-- ROLLBACK 28
-- REVOKE EXECUTE ON PROCEDURE mall.ops_lock_execution_auth FROM 'ops_definer'@'%';

-- 29/34 ops_definer: ops_plan_transition EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_plan_transition TO 'ops_definer'@'%';
-- ROLLBACK 29
-- REVOKE EXECUTE ON PROCEDURE mall.ops_plan_transition FROM 'ops_definer'@'%';

-- 30/34 ops_definer: ops_request_cancel EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_request_cancel TO 'ops_definer'@'%';
-- ROLLBACK 30
-- REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_definer'@'%';

-- 31/34 ops_definer: ops_run_append_evidence EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_run_append_evidence TO 'ops_definer'@'%';
-- ROLLBACK 31
-- REVOKE EXECUTE ON PROCEDURE mall.ops_run_append_evidence FROM 'ops_definer'@'%';

-- 32/34 ops_definer: ops_run_draft_plan EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_run_draft_plan TO 'ops_definer'@'%';
-- ROLLBACK 32
-- REVOKE EXECUTE ON PROCEDURE mall.ops_run_draft_plan FROM 'ops_definer'@'%';

-- 33/34 ops_definer: ops_run_lifecycle EXECUTE
GRANT EXECUTE ON PROCEDURE mall.ops_run_lifecycle TO 'ops_definer'@'%';
-- ROLLBACK 33
-- REVOKE EXECUTE ON PROCEDURE mall.ops_run_lifecycle FROM 'ops_definer'@'%';

-- 34/34 ops_definer: ops_compute_command_digest EXECUTE
GRANT EXECUTE ON FUNCTION mall.ops_compute_command_digest TO 'ops_definer'@'%';
-- ROLLBACK 34
-- REVOKE EXECUTE ON FUNCTION mall.ops_compute_command_digest FROM 'ops_definer'@'%';
