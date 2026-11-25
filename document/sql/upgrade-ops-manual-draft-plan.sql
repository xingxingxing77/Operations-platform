-- ============================================================================
-- upgrade-ops-manual-draft-plan.sql
-- P1-2 人工建计划受控入口（2026-11-25）：保留 L0a-2 的 ops_writer 无计划直插权限。
-- 执行口径：D92 四步硬序；本脚本只建一枚过程并补最小授权，不改表、不放宽运行账号 INSERT。
-- 回滚：DROP PROCEDURE + REVOKE 两条 EXECUTE + REVOKE definer 9 列 INSERT。
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

DROP PROCEDURE IF EXISTS `mall`.`ops_manual_draft_plan`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_manual_draft_plan`(
  IN p_incident_id    BIGINT UNSIGNED,
  IN p_action         VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_preconditions  JSON,
  IN p_params         JSON,
  IN p_risk_level     TINYINT,
  IN p_risk_hint      VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_reason         VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_created_by     VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '人工建计划唯一写入入口：事件活动态校验；只插 9 列 PLAN_READY；⛔ 无审批/执行字段'
BEGIN
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_plan_id   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_version   INT          DEFAULT NULL;
  DECLARE v_attempt   INT          DEFAULT 0;
  DECLARE v_dup       INT          DEFAULT 0;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status` INTO v_status
    FROM mall.ops_incident WHERE id = p_incident_id;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_INCIDENT'; SET v_reason = CONCAT('incident_id=', p_incident_id);
  ELSEIF v_status NOT IN (1, 2, 3, 5) THEN
    SET v_code = 'INCIDENT_NOT_ACTIVE';
    SET v_reason = CONCAT('事件当前状态不允许人工建计划：status=', v_status);
  ELSEIF p_action IS NULL OR p_action = '' THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_action 必填（注册表动作名）';
  ELSEIF p_risk_level IS NULL OR p_risk_level NOT IN (0, 1, 2, 3) THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_risk_level 只允许 0/1/2/3';
  ELSEIF p_preconditions IS NULL THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_preconditions 必填（计划时条件快照）';
  ELSEIF p_created_by IS NULL OR p_created_by = '' THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_created_by 必填（人工发起人）';
  ELSE
    draft_loop: LOOP
      SET v_attempt = v_attempt + 1;
      SET v_dup = 0;
      SELECT COALESCE(MAX(`version`), 0) + 1 INTO v_version
        FROM mall.ops_repair_plan WHERE incident_id = p_incident_id;
      BEGIN
        DECLARE CONTINUE HANDLER FOR 1062 SET v_dup = 1;
        INSERT INTO mall.ops_repair_plan
              (incident_id, `version`, `action`, `preconditions`, `params`,
               `risk_level`, `risk_hint`, `reason`, `created_by`)
        VALUES (p_incident_id, v_version, LEFT(p_action, 64), p_preconditions,
                IFNULL(p_params, JSON_OBJECT()), p_risk_level, LEFT(p_risk_hint, 8),
                LEFT(p_reason, 500), LEFT(p_created_by, 32));
        SET v_plan_id = LAST_INSERT_ID();
      END;
      IF v_dup = 0 THEN
        SET v_code = 'DRAFTED';
        SET v_reason = CONCAT('人工草稿已落 PLAN_READY，version=', v_version);
        LEAVE draft_loop;
      END IF;
      IF EXISTS (SELECT 1 FROM mall.ops_repair_plan
                  WHERE incident_id = p_incident_id AND `plan_active` IS NOT NULL) THEN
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

  SELECT v_code AS result_code, v_reason AS reason, p_incident_id AS incident_id,
         v_plan_id AS plan_id, v_version AS plan_version, v_status AS actual_status;
END$$
DELIMITER ;

-- 定义者只补本过程必需的 9 列 INSERT（G-102 同形）；运行账号仍无直插权限。
GRANT INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by)
  ON mall.ops_repair_plan TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_manual_draft_plan TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_manual_draft_plan TO 'ops_writer'@'%';

-- 手工回滚：
-- DROP PROCEDURE IF EXISTS mall.ops_manual_draft_plan;
-- REVOKE EXECUTE ON PROCEDURE mall.ops_manual_draft_plan FROM 'ops_writer'@'%';
-- REVOKE EXECUTE ON PROCEDURE mall.ops_manual_draft_plan FROM 'ops_definer'@'%';
-- REVOKE INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by)
--   ON mall.ops_repair_plan FROM 'ops_definer'@'%';
