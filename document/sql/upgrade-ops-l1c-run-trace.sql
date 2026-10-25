-- =====================================================================
-- upgrade-ops-l1c-run-trace.sql — L1c：worker 根 trace 的触发 trace 列
--
-- 背景：诊断 worker 在后台另起一条根 trace（异步长等待不拉成跨天 span，L1c §9）。
--   worker 需要知道「是哪条触发请求建了这个 run」才能写 ops_trace_link 的
--   async_new_trace 关系行；admin 建 run 的请求本身带完整 W3C 上下文 ⇒
--   建 run 时把 traceparent 原样落列，worker 读取后写关系行（⛔ 猜 ID）。
--
-- 幂等：ADD COLUMN 与列级 GRANT 都只跑一次；重跑前先查 information_schema。
-- 回滚：见 docs/database/schema-changes.md 第 27 行。
-- =====================================================================

ALTER TABLE `ops_diagnosis_run`
  ADD COLUMN `trace_id` VARCHAR(64) NULL
    COMMENT 'L1c：建 run 时写入的触发 traceparent（worker 据此写 ops_trace_link；⛔ 拿随机 ID 占位）'
    AFTER `incident_id`;

-- ops_writer_admin 是 mall-admin 的最小权限账号；列级 INSERT 清单 +trace_id（其余列不变）
GRANT INSERT (incident_id, trace_id, hypotheses, missing_evidence, diagnosis, step_trace,
              agents, messages, model_version, queue_deadline_at, convergence_deadline_at)
  ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%';
