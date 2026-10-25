-- ============================================================================
-- upgrade-ops-l0a2-guards.sql
-- 补课线 L0a-2（2026-10-24）：证据/草稿写入受控过程 + 撤回草稿直插
-- 执行口径：D92 四步硬序；本脚本无表结构变更，只建两枚过程并调整授权。
-- 回滚：DROP PROCEDURE ops_run_append_evidence / ops_run_draft_plan；
--       GRANT INSERT (九列) ON ops_repair_plan TO 'ops_writer'；保留证据表 INSERT（检测器仍用）。
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

-- ---------------------------------------------------------------------
-- 3.6b 过程 ops_run_append_evidence —— 诊断期证据唯一写入入口（L0a-2）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_run_append_evidence`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_run_append_evidence`(
  IN p_run_id         BIGINT UNSIGNED,
  IN p_owner          VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_fence          INT UNSIGNED,
  IN p_source_type    TINYINT,
  IN p_reference_id   VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_payload        JSON,
  IN p_collected_by   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '诊断期证据唯一写入入口：run/owner/fence/租约/状态 2|6 校验；incident_id 取自 run，⛔ 调用方自报'
BEGIN
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_incident  BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_lease     DATETIME     DEFAULT NULL;
  DECLARE v_fence     INT UNSIGNED DEFAULT NULL;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_evidence_id BIGINT UNSIGNED DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  IF p_source_type IS NULL OR p_source_type NOT IN (1, 2, 3, 4) THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_source_type 只允许 1/2/3/4';
  ELSEIF p_reference_id IS NULL OR p_reference_id = '' THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_reference_id 必填（可溯源的对象/接口摘要）';
  ELSEIF p_payload IS NULL THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_payload 必填（快照原则：不存再去查的引用）';
  ELSE
    SELECT `status`, `incident_id`, `worker_owner`, `lease_until`, `fence`
      INTO v_status, v_incident, v_owner, v_lease, v_fence
      FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;
    IF v_found = 0 THEN
      SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
    ELSEIF NOT (v_owner <=> p_owner AND v_lease > NOW() AND v_fence <=> p_fence
                AND v_status IN (2, 6)) THEN
      SET v_code = 'LEASE_NOT_HELD';
      SET v_reason = '证据写入走 run/owner/租约/fence 三件套，且 status 必须是 2/6';
    ELSE
      INSERT INTO mall.ops_incident_evidence
            (incident_id, source_type, reference_id, payload, observed_at, collected_by)
      VALUES (v_incident, p_source_type, LEFT(p_reference_id, 255), p_payload, NOW(),
              LEFT(IFNULL(NULLIF(p_collected_by, ''), 'diagnoser'), 32));
      SET v_evidence_id = LAST_INSERT_ID();
      SET v_code = 'APPENDED'; SET v_reason = '证据已按 run 的 incident 绑定写入';
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id,
         v_incident AS incident_id, v_evidence_id AS evidence_id,
         v_status AS actual_status, v_owner AS actual_owner,
         v_lease AS actual_lease_until, v_fence AS actual_fence;
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- 3.6c 过程 ops_run_draft_plan —— 诊断期草稿计划唯一写入入口（L0a-2）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_run_draft_plan`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_run_draft_plan`(
  IN p_run_id         BIGINT UNSIGNED,
  IN p_owner          VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_fence          INT UNSIGNED,
  IN p_action         VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_preconditions  JSON,
  IN p_params         JSON,
  IN p_risk_level     TINYINT,
  IN p_risk_hint      VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_reason         VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '诊断期草稿唯一写入入口：run/owner/fence/租约/status=2 校验；incident_id 取自 run；只产 PLAN_READY'
BEGIN
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_incident  BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_lease     DATETIME     DEFAULT NULL;
  DECLARE v_fence     INT UNSIGNED DEFAULT NULL;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_plan_id   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_version   INT          DEFAULT NULL;
  DECLARE v_attempt   INT          DEFAULT 0;
  DECLARE v_dup       INT          DEFAULT 0;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status`, `incident_id`, `worker_owner`, `lease_until`, `fence`
    INTO v_status, v_incident, v_owner, v_lease, v_fence
    FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
  ELSEIF NOT (v_owner <=> p_owner AND v_lease > NOW() AND v_fence <=> p_fence AND v_status = 2) THEN
    SET v_code = 'LEASE_NOT_HELD';
    SET v_reason = '草稿写入走 run/owner/租约/fence 三件套，且 status 必须是 RUNNING(2)';
  ELSEIF p_action IS NULL OR p_action = '' THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_action 必填（注册表动作名）';
  ELSEIF p_risk_level IS NULL OR p_risk_level NOT IN (0, 1, 2, 3) THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_risk_level 只允许 0/1/2/3';
  ELSEIF p_preconditions IS NULL THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_preconditions 必填（计划时的条件快照）';
  ELSE
    draft_loop: LOOP
      SET v_attempt = v_attempt + 1;
      SET v_dup = 0;
      SELECT COALESCE(MAX(`version`), 0) + 1 INTO v_version
        FROM mall.ops_repair_plan WHERE incident_id = v_incident;
      BEGIN
        DECLARE CONTINUE HANDLER FOR 1062 SET v_dup = 1;
        INSERT INTO mall.ops_repair_plan
              (incident_id, `version`, `action`, `preconditions`, `params`,
               `risk_level`, `risk_hint`, `reason`, `created_by`)
        VALUES (v_incident, v_version, LEFT(p_action, 64), p_preconditions, p_params,
                p_risk_level, LEFT(p_risk_hint, 8), LEFT(p_reason, 500), 'agent');
        SET v_plan_id = LAST_INSERT_ID();
      END;
      IF v_dup = 0 THEN
        SET v_code = 'DRAFTED';
        SET v_reason = CONCAT('草稿已落 PLAN_READY，version=', v_version);
        LEAVE draft_loop;
      END IF;
      IF EXISTS (SELECT 1 FROM mall.ops_repair_plan
                  WHERE incident_id = v_incident AND `plan_active` IS NOT NULL) THEN
        SET v_code = 'ACTIVE_PLAN_EXISTS';
        SET v_reason = '该 incident 已有活动计划（唯一键）；不抢占、不修改旧行';
        LEAVE draft_loop;
      END IF;
      IF v_attempt >= 3 THEN
        SET v_code = 'VERSION_CONFLICT';
        SET v_reason = '版号并发冲突重试 3 次仍未收敛';
        LEAVE draft_loop;
      END IF;
    END LOOP draft_loop;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id,
         v_incident AS incident_id, v_plan_id AS plan_id, v_version AS plan_version,
         v_status AS actual_status, v_owner AS actual_owner,
         v_lease AS actual_lease_until, v_fence AS actual_fence;
END$$
DELIMITER ;
-- ---------------------------------------------------------------- 授权
-- 定义者：两枚过程要能写证据表 / 计划表；DROP PROCEDURE 会清 procs_priv ⇒ EXECUTE 必须重授
GRANT SELECT, INSERT (incident_id, source_type, reference_id, payload, observed_at, collected_by)
  ON mall.ops_incident_evidence TO 'ops_definer'@'%';
GRANT SELECT, INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by)
  ON mall.ops_repair_plan TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_run_append_evidence TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_run_draft_plan TO 'ops_definer'@'%';
-- 运行账号：只保留过程 EXECUTE；草稿直插撤回
GRANT EXECUTE ON PROCEDURE mall.ops_run_append_evidence TO 'ops_writer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_run_draft_plan TO 'ops_writer'@'%';
REVOKE INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by)
  ON mall.ops_repair_plan FROM 'ops_writer'@'%';

-- ---------------------------------------------------------------- 回滚（手工）
-- DROP PROCEDURE IF EXISTS mall.ops_run_append_evidence;
-- DROP PROCEDURE IF EXISTS mall.ops_run_draft_plan;
-- GRANT INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by)
--   ON mall.ops_repair_plan TO 'ops_writer'@'%';
