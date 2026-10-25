-- ============================================================================
-- upgrade-ops-l1a-detect-upsert.sql
-- 补课线 L1a（2026-10-24）：检测器事件 upsert + 证据幂等补齐
-- 执行口径：D92；本脚本无表结构变更，只建一枚过程并调整授权。
-- 回滚：DROP PROCEDURE ops_detect_upsert_incident；检测器代码回退到 upsert_incident+append_evidence。
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

-- ---------------------------------------------------------------------
-- 3.6d 过程 ops_detect_upsert_incident —— 检测器事件 upsert + 证据补齐（L1a）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_detect_upsert_incident`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_detect_upsert_incident`(
  IN p_incident_no   VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_fingerprint   VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_type          VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_severity      TINYINT,
  IN p_order_id      BIGINT UNSIGNED,
  IN p_order_sn      VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_title         VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_evidences     JSON)
  SQL SECURITY DEFINER
  COMMENT '检测器唯一写入入口：同指纹活动期归并；证据按 (incident, source_type, reference_id) 幂等补齐'
BEGIN
  DECLARE v_id        BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_created   INT DEFAULT 0;
  DECLARE v_inserted  INT DEFAULT 0;
  DECLARE v_total     INT DEFAULT 0;
  DECLARE v_i         INT DEFAULT 0;
  DECLARE v_item      JSON;
  DECLARE v_source_type TINYINT DEFAULT NULL;
  DECLARE v_reference_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_payload   JSON;

  INSERT INTO mall.ops_incident
        (incident_no, fingerprint, `type`, severity, order_id, order_sn, title, detected_at, source)
  VALUES (p_incident_no, p_fingerprint, p_type, p_severity, p_order_id, p_order_sn, p_title, NOW(), 1)
  ON DUPLICATE KEY UPDATE
        `last_seen_at` = NOW(),
        `detect_count` = `detect_count` + 1;
  IF ROW_COUNT() = 1 THEN
    SET v_id = LAST_INSERT_ID();
    SET v_created = 1;
  ELSE
    -- ⛔ 不写 id=LAST_INSERT_ID(id)（那要 definer 对 id 列有 UPDATE）；归并分支按活动指纹回读
    SET v_created = 0;
    SELECT id INTO v_id FROM mall.ops_incident
      WHERE fingerprint = p_fingerprint AND status IN (1, 2, 3, 5)
      ORDER BY id DESC LIMIT 1;
    SET v_id = IFNULL(v_id, 0);
  END IF;

  SET v_total = IFNULL(JSON_LENGTH(p_evidences), 0);
  WHILE v_i < v_total DO
    SET v_item = JSON_EXTRACT(p_evidences, CONCAT('$[', v_i, ']'));
    SET v_source_type = CAST(JSON_UNQUOTE(JSON_EXTRACT(v_item, '$.source_type')) AS UNSIGNED);
    SET v_reference_id = JSON_UNQUOTE(JSON_EXTRACT(v_item, '$.reference_id'));
    SET v_payload = IFNULL(JSON_EXTRACT(v_item, '$.payload'), JSON_OBJECT());
    IF v_source_type IN (1, 2, 3, 4) AND v_reference_id IS NOT NULL AND v_reference_id <> ''
       AND NOT EXISTS (SELECT 1 FROM mall.ops_incident_evidence
                        WHERE incident_id = v_id AND source_type = v_source_type
                          AND reference_id = LEFT(v_reference_id, 255)) THEN
      INSERT INTO mall.ops_incident_evidence
            (incident_id, source_type, reference_id, payload, observed_at, collected_by)
      VALUES (v_id, v_source_type, LEFT(v_reference_id, 255), v_payload, NOW(), 'detector');
      SET v_inserted = v_inserted + ROW_COUNT();
    END IF;
    SET v_i = v_i + 1;
  END WHILE;

  SELECT IF(v_id = 0, 'UPSERT_FAILED', 'UPSERTED') AS result_code,
         v_id AS incident_id, v_created AS created,
         v_inserted AS evidence_inserted, v_total AS evidence_total;
END$$
DELIMITER ;
-- ---------------------------------------------------------------- 授权
GRANT SELECT, INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source),
      UPDATE (last_seen_at, detect_count) ON mall.ops_incident TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_writer'@'%';

-- ---------------------------------------------------------------- 回滚（手工）
-- DROP PROCEDURE IF EXISTS mall.ops_detect_upsert_incident;
