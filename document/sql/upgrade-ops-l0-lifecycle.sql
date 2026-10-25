-- ============================================================================
-- upgrade-ops-l0-lifecycle.sql
-- 补课线 L0a（2026-10-24）：run 生命周期截止/所有权/终结原子化 + 排队到期收口
-- 执行口径：D92 四步硬序（备份 → 只动 cm-mysql 的 mall → 双栏验证 → 删临时备份）
-- 回滚：代码回退 → DROP PROCEDURE mall.ops_run_lifecycle 后重跑旧版 §3.6；
--       新列全可空，⛔ 不必 DROP COLUMN（老代码不感知）；真要回收见文末。
-- 说明：本脚本只改本机 mall 库；⛔ 生产/其他环境归用户/DBA。
-- ============================================================================
SET NAMES utf8mb4;
USE `mall`;

-- ---------------------------------------------------------------- 1. DDL
ALTER TABLE `ops_diagnosis_run`
  ADD COLUMN `terminal_reason` VARCHAR(191) NULL COMMENT '终态原因（脱敏；L0a）' AFTER `finished_at`,
  ADD COLUMN `snapshot_version` INT UNSIGNED NULL COMMENT '结果快照版本；终态事务 +1（L0a）' AFTER `terminal_reason`,
  ADD COLUMN `plan_generation_status` VARCHAR(32) NULL COMMENT '草稿生成状态（L0a）' AFTER `snapshot_version`,
  ADD COLUMN `plan_generation_reason` VARCHAR(191) NULL COMMENT '草稿失败/跳过原因（L0a）' AFTER `plan_generation_status`,
  ADD COLUMN `queue_deadline_at` DATETIME NULL COMMENT '排队截止（受理 + 120s；L0a）' AFTER `fence`,
  ADD COLUMN `started_at` DATETIME NULL COMMENT '首次领取时间（L0a）' AFTER `queue_deadline_at`,
  ADD COLUMN `deadline_at` DATETIME NULL COMMENT '执行截止（首次领取 + 300s；L0a）' AFTER `started_at`,
  ADD COLUMN `convergence_deadline_at` DATETIME NULL COMMENT '收敛截止（deadline_at + 5s；L0a）' AFTER `deadline_at`,
  ADD KEY `idx_ops_run_claim` (`status`, `queue_deadline_at`),
  ADD KEY `idx_ops_run_recover` (`status`, `lease_until`, `deadline_at`);

-- ---------------------------------------------------------------- 2. 存量回填
UPDATE `ops_diagnosis_run`
   SET `queue_deadline_at` = DATE_ADD(`create_time`, INTERVAL 120 SECOND)
 WHERE `queue_deadline_at` IS NULL;

UPDATE `ops_diagnosis_run`
   SET `convergence_deadline_at` = DATE_ADD(`queue_deadline_at`, INTERVAL 5 SECOND)
 WHERE `convergence_deadline_at` IS NULL;

UPDATE `ops_diagnosis_run`
   SET `started_at` = `create_time`,
       `deadline_at` = DATE_ADD(`create_time`, INTERVAL 300 SECOND),
       `convergence_deadline_at` = DATE_ADD(DATE_ADD(`create_time`, INTERVAL 300 SECOND), INTERVAL 5 SECOND)
 WHERE `status` IN (2, 6) AND `started_at` IS NULL;

-- ---------------------------------------------------------------- 3. 授权
-- 定义者要能写新增列（G-61 的列清单同步扩充）
GRANT UPDATE (queue_deadline_at, started_at, deadline_at, convergence_deadline_at,
              terminal_reason, snapshot_version, plan_generation_status, plan_generation_reason)
  ON mall.ops_diagnosis_run TO 'ops_definer'@'%';
-- admin 建 run 时写入排队截止与收敛截止（G-85 的 INSERT 列清单同步扩充）
GRANT INSERT (queue_deadline_at, convergence_deadline_at)
  ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%';
-- 运行账号不再直写内容列：唯一入口是 op=4 的终态快照
-- （若这里报 1147「no such grant」，说明本来就没授过，可跳过该句继续）
REVOKE UPDATE (hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version)
  ON mall.ops_diagnosis_run FROM 'ops_writer'@'%';

-- ---------------------------------------------------------------- 4. 过程
-- ---------------------------------------------------------------------
-- 3.6 过程 ops_run_lifecycle —— run 生命周期唯一写入入口
--     补课线 L0a：1 领取 / 2 续租 / 3 夺权 / 4 收口 / 5 排队到期收口
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_run_lifecycle`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_run_lifecycle`(
  IN p_run_id         BIGINT UNSIGNED,
  IN p_op             TINYINT,
  IN p_caller_owner   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_lease_seconds  INT,
  IN p_expect_fence   INT UNSIGNED,
  IN p_final_status   TINYINT,
  IN p_snapshot       JSON)
  SQL SECURITY DEFINER
  COMMENT 'run 生命周期唯一写入入口（1 领取 / 2 续租 / 3 夺权 / 4 收口 / 5 排队到期收口）：fence 递增只发生在领取与夺权；收口把终态快照+终态 status+终态事件一次原子提交'
BEGIN
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_lease     DATETIME     DEFAULT NULL;
  DECLARE v_fence     INT UNSIGNED DEFAULT NULL;
  DECLARE v_seq       BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_new_seq   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_new_fence INT UNSIGNED DEFAULT NULL;
  DECLARE v_rc        INT          DEFAULT 0;
  DECLARE v_ev_rc     INT          DEFAULT 0;
  DECLARE v_event_type VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_terminal   INT         DEFAULT 0;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_incident  BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_queue_deadline DATETIME DEFAULT NULL;
  DECLARE v_started   DATETIME     DEFAULT NULL;
  DECLARE v_deadline  DATETIME     DEFAULT NULL;
  DECLARE v_convergence DATETIME   DEFAULT NULL;
  DECLARE v_terminal_reason VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_snapshot_version INT UNSIGNED DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status`, `worker_owner`, `lease_until`, `fence`, `last_event_seq`, `incident_id`,
         `queue_deadline_at`, `started_at`, `deadline_at`, `convergence_deadline_at`, `snapshot_version`
    INTO v_status, v_owner, v_lease, v_fence, v_seq, v_incident,
         v_queue_deadline, v_started, v_deadline, v_convergence, v_snapshot_version
    FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
  ELSEIF p_op = 5 THEN
    /* 排队到期收口：不要求 owner/租约，由恢复扫描按 DB 时钟裁决；只对 QUEUED 且已过 queue_deadline_at 生效 */
    IF p_caller_owner IS NULL OR p_caller_owner = '' THEN
      SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_caller_owner 必填（到期扫描身份）';
    ELSEIF v_status IN (3, 4, 5, 7) THEN
      SET v_code = 'ALREADY_TERMINAL'; SET v_reason = CONCAT('status=', v_status, ' 已终态');
    ELSEIF v_status <> 1 THEN
      SET v_code = 'NOT_QUEUED'; SET v_reason = CONCAT('status=', v_status, ' 非 QUEUED(1)');
    ELSEIF v_queue_deadline IS NULL OR v_queue_deadline > NOW() THEN
      SET v_code = 'NOT_EXPIRED';
      SET v_reason = CONCAT('queue_deadline_at=', IFNULL(CAST(v_queue_deadline AS CHAR), 'NULL'));
    ELSE
      SET v_new_seq = v_seq + 1;
      UPDATE mall.ops_diagnosis_run
         SET `status` = 4,
             `finished_at` = NOW(),
             `terminal_reason` = 'QUEUE_TIMEOUT',
             `snapshot_version` = COALESCE(`snapshot_version`, 0) + 1,
             `last_event_seq` = v_new_seq
       WHERE id = p_run_id AND `status` = 1
         AND `queue_deadline_at` IS NOT NULL AND `queue_deadline_at` <= NOW();
      SET v_rc = ROW_COUNT();
      IF v_rc = 0 THEN
        SET v_code = 'CONFLICT'; SET v_new_seq = NULL;
        SET v_reason = '条件更新 0 行（并发收口或排队期限已变）';
      ELSE
        INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
        VALUES (p_run_id, v_new_seq, 'run_failed', p_caller_owner,
                JSON_OBJECT('final_status', 4, 'terminal_reason', 'QUEUE_TIMEOUT'));
        SET v_ev_rc = ROW_COUNT();
        INSERT INTO mall.ops_audit_event
              (incident_id, actor, `action`, before_state, after_state, detail, event_key)
        VALUES (v_incident, CONCAT('svc:', p_caller_owner), 'EXECUTE', '1', '4',
                JSON_OBJECT('run_id', p_run_id, 'trigger', 'queue_timeout',
                            'queue_deadline_at', CAST(v_queue_deadline AS CHAR)),
                CONCAT('run:', p_run_id, ':queue_timeout'));
        SET v_ev_rc = v_ev_rc + ROW_COUNT();
        SET v_code = 'QUEUE_TIMEOUT_FINALIZED';
        SET v_reason = CONCAT('QUEUED 到期收口为 FAILED，事件 seq=', v_new_seq);
        SET v_status = 4;
        SET v_terminal_reason = 'QUEUE_TIMEOUT';
        SET v_snapshot_version = COALESCE(v_snapshot_version, 0) + 1;
      END IF;
    END IF;
  ELSEIF p_caller_owner IS NULL OR p_caller_owner = '' THEN
    SET v_code = 'PRECONDITION_FAILED';
    SET v_reason = 'p_caller_owner 必填（进程身份 mall.ops.worker-id，⛔ 请求体/模型输出）';
  ELSEIF p_lease_seconds IS NULL OR p_lease_seconds < 1 OR p_lease_seconds > 3600 THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_lease_seconds 必须在 1~3600 秒之间';
  ELSEIF p_op = 1 THEN
    IF v_status <> 1 THEN
      SET v_code = 'NOT_CLAIMABLE'; SET v_reason = CONCAT('status=', v_status, ' 非 QUEUED(1)');
    ELSEIF v_queue_deadline IS NULL THEN
      SET v_code = 'QUEUE_DEADLINE_MISSING';
      SET v_reason = 'queue_deadline_at 未设置：建 run 必须写入受理后 120s 的排队截止';
    ELSEIF v_queue_deadline <= NOW() THEN
      SET v_code = 'QUEUE_TIMEOUT';
      SET v_reason = '排队截止已到 ⇒ 不得领取，交 op=5 收口（⛔ 先跑模型再失败）';
    ELSEIF v_lease IS NOT NULL AND v_lease > NOW() THEN
      SET v_code = 'ALREADY_CLAIMED'; SET v_reason = CONCAT('仍被 ', v_owner, ' 持有至 ', v_lease);
    ELSE
      UPDATE mall.ops_diagnosis_run
         SET `worker_owner` = p_caller_owner,
             `lease_until`  = DATE_ADD(NOW(), INTERVAL p_lease_seconds SECOND),
             `heartbeat_at` = NOW(),
             `fence`        = `fence` + 1,
             `status`       = 2,
             `started_at`   = IFNULL(`started_at`, NOW()),
             `deadline_at`  = DATE_ADD(IFNULL(`started_at`, NOW()), INTERVAL 300 SECOND),
             `convergence_deadline_at` = DATE_ADD(DATE_ADD(IFNULL(`started_at`, NOW()), INTERVAL 300 SECOND), INTERVAL 5 SECOND)
       WHERE id = p_run_id AND `status` = 1
         AND (`lease_until` IS NULL OR `lease_until` <= NOW())
         AND `queue_deadline_at` IS NOT NULL AND `queue_deadline_at` > NOW();
      SET v_rc = ROW_COUNT();
      IF v_rc = 0 THEN
        SET v_code = 'ALREADY_CLAIMED';
        SET v_reason = '并发两路只有一个领到：条件更新 0 行（含排队到期/已被领走）';
      ELSE
        SET v_new_fence = v_fence + 1;
        SET v_code = 'CLAIMED'; SET v_reason = '领取成功，fence 已递增，执行截止与收敛截止已固定';
        SET v_status = 2;
        SET v_started = IFNULL(v_started, NOW());
        SET v_deadline = DATE_ADD(v_started, INTERVAL 300 SECOND);
        SET v_convergence = DATE_ADD(v_deadline, INTERVAL 5 SECOND);
      END IF;
    END IF;
  ELSEIF p_op = 2 THEN
    IF NOT (v_owner <=> p_caller_owner AND v_lease > NOW() AND v_fence <=> p_expect_fence
            AND v_status IN (2, 6)) THEN
      SET v_rc = 0;
      SET v_code = 'LEASE_NOT_HELD'; SET v_reason = '续租走所有权三件套，且 status 必须是 2/6';
    ELSE
      UPDATE mall.ops_diagnosis_run
         SET `lease_until` = DATE_ADD(NOW(), INTERVAL p_lease_seconds SECOND), `heartbeat_at` = NOW()
       WHERE id = p_run_id AND `worker_owner` = p_caller_owner
         AND `lease_until` > NOW() AND `fence` = p_expect_fence AND `status` IN (2, 6);
      -- 同一秒内再续租时新值恰等于旧值，affected-rows 会报 0（值没变 ≠ 没改到）⇒ 更新后复读定判
      SET v_found = 1;
      SELECT `worker_owner`, `lease_until`, `fence`, `status`
        INTO v_owner, v_lease, v_fence, v_status
        FROM mall.ops_diagnosis_run WHERE id = p_run_id;
      IF v_found = 0 THEN
        SET v_rc = 0;
        SET v_code = 'LEASE_NOT_HELD'; SET v_reason = '续租后回读：run 已不存在';
      ELSEIF v_owner <=> p_caller_owner AND v_lease > NOW() AND v_fence <=> p_expect_fence
             AND v_status IN (2, 6) THEN
        SET v_rc = 1;
        SET v_code = 'RENEWED'; SET v_reason = '租约前移；fence/status/deadline 都不动';
      ELSE
        SET v_rc = 0;
        SET v_code = 'LEASE_NOT_HELD'; SET v_reason = '续租后回读不成立（已被夺权或已进终态）';
      END IF;
    END IF;
  ELSEIF p_op = 3 THEN
    IF v_status NOT IN (2, 6) THEN
      SET v_code = 'TAKEOVER_REFUSED';
      SET v_reason = CONCAT('status=', v_status, ' 非 RUNNING/CANCELLING ⇒ ⛔ 对终态夺权');
    ELSEIF (v_lease IS NOT NULL AND v_lease >= NOW())
           AND (v_deadline IS NULL OR v_deadline > NOW()) THEN
      SET v_code = 'TAKEOVER_REFUSED';
      SET v_reason = CONCAT('租约未过期且执行截止未到（lease_until=',
                            IFNULL(CAST(v_lease AS CHAR), 'NULL'), ', deadline_at=',
                            IFNULL(CAST(v_deadline AS CHAR), 'NULL'), '）');
    ELSEIF v_owner <=> p_caller_owner THEN
      SET v_code = 'TAKEOVER_REFUSED'; SET v_reason = '持有者自己不需夺权，走续租(op=2)';
    ELSE
      UPDATE mall.ops_diagnosis_run
         SET `worker_owner` = p_caller_owner,
             `lease_until`  = DATE_ADD(NOW(), INTERVAL p_lease_seconds SECOND),
             `heartbeat_at` = NOW(),
             `fence`        = `fence` + 1
       WHERE id = p_run_id AND `status` IN (2, 6)
         AND ( (`lease_until` IS NOT NULL AND `lease_until` < NOW())
               OR (`deadline_at` IS NOT NULL AND `deadline_at` <= NOW()) )
         AND NOT (`worker_owner` <=> p_caller_owner);
      SET v_rc = ROW_COUNT();
      IF v_rc = 0 THEN
        SET v_code = 'TAKEOVER_REFUSED'; SET v_reason = '条件更新 0 行（他人已先夺权）';
      ELSE
        SET v_new_fence = v_fence + 1;
        SET v_code = 'TAKEN_OVER';
        SET v_reason = '唯一授权撤销点=本事务成功提交新 fence（租约过期或持久截止到期只是夺权资格）';
        INSERT INTO mall.ops_audit_event
              (incident_id, actor, `action`, before_state, after_state, detail, event_key)
        VALUES (NULL, CONCAT('svc:', p_caller_owner), 'EXECUTE',
                CAST(v_status AS CHAR), CAST(v_status AS CHAR),
                JSON_OBJECT('run_id', p_run_id, 'previous_owner', v_owner,
                            'previous_fence', v_fence, 'new_fence', v_new_fence,
                            'trigger', IF(v_deadline IS NOT NULL AND v_deadline <= NOW(),
                                          'deadline_expired', 'lease_expired')),
                CONCAT('run:', p_run_id, ':takeover:', v_new_fence));
        SET v_ev_rc = v_ev_rc + ROW_COUNT();
      END IF;
    END IF;
  ELSEIF p_op = 4 THEN
    IF NOT (v_owner <=> p_caller_owner AND v_lease > NOW() AND v_fence <=> p_expect_fence) THEN
      SET v_code = 'LEASE_NOT_HELD'; SET v_reason = '收口走所有权三件套';
    ELSEIF NOT ((v_status = 2 AND p_final_status IN (3, 4, 5, 6)) OR (v_status = 6 AND p_final_status = 7)) THEN
      SET v_code = 'ILLEGAL_EDGE';
      SET v_reason = CONCAT('边 ', v_status, '>', p_final_status,
                            ' 不在 §4.3 run 字典内（只允许 2>{3,4,5,6} 与 6>7）');
    ELSE
      SET v_terminal = IF(p_final_status IN (3, 4, 5, 7), 1, 0);
      SET v_event_type = CASE p_final_status
            WHEN 3 THEN 'run_completed' WHEN 4 THEN 'run_failed'
            WHEN 5 THEN 'run_insufficient_evidence' WHEN 6 THEN 'run_cancelling'
            WHEN 7 THEN 'run_cancelled' END;
      SET v_new_seq = v_seq + 1;
      IF v_terminal = 1 AND JSON_CONTAINS_PATH(p_snapshot, 'one', '$.terminal_reason') THEN
        SET v_terminal_reason = LEFT(JSON_UNQUOTE(JSON_EXTRACT(p_snapshot, '$.terminal_reason')), 191);
      END IF;
      IF v_terminal = 1 THEN
        SET v_snapshot_version = COALESCE(v_snapshot_version, 0) + 1;
      END IF;
      /* 终态快照（含内容列）+ 终态 status + 序号水位 = 一条 UPDATE 原子提交；事件紧随其后、同一事务 */
      UPDATE mall.ops_diagnosis_run
         SET `status`         = p_final_status,
             `finished_at`    = IF(v_terminal = 1, NOW(), `finished_at`),
             `last_event_seq` = v_new_seq,
             `heartbeat_at`   = NOW(),
             `agents`         = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.agents'),
                                   JSON_EXTRACT(p_snapshot, '$.agents'), `agents`),
             `messages`       = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.messages'),
                                   JSON_EXTRACT(p_snapshot, '$.messages'), `messages`),
             `step_trace`     = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.step_trace'),
                                   JSON_EXTRACT(p_snapshot, '$.step_trace'), `step_trace`),
             `diagnosis`      = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.diagnosis'),
                                   JSON_EXTRACT(p_snapshot, '$.diagnosis'), `diagnosis`),
             `hypotheses`     = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.hypotheses'),
                                   JSON_EXTRACT(p_snapshot, '$.hypotheses'), `hypotheses`),
             `missing_evidence` = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.missing_evidence'),
                                     JSON_EXTRACT(p_snapshot, '$.missing_evidence'), `missing_evidence`),
             `model_version`  = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.model_version'),
                                   JSON_UNQUOTE(JSON_EXTRACT(p_snapshot, '$.model_version')), `model_version`),
             `terminal_reason` = IF(v_terminal = 1, v_terminal_reason, `terminal_reason`),
             `snapshot_version` = IF(v_terminal = 1, v_snapshot_version, `snapshot_version`),
             `plan_generation_status` = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.plan_generation_status'),
                                           LEFT(JSON_UNQUOTE(JSON_EXTRACT(p_snapshot, '$.plan_generation_status')), 32),
                                           `plan_generation_status`),
             `plan_generation_reason` = IF(JSON_CONTAINS_PATH(p_snapshot, 'one', '$.plan_generation_reason'),
                                           LEFT(JSON_UNQUOTE(JSON_EXTRACT(p_snapshot, '$.plan_generation_reason')), 191),
                                           `plan_generation_reason`)
       WHERE id = p_run_id AND `worker_owner` = p_caller_owner
         AND `lease_until` > NOW() AND `fence` = p_expect_fence AND `status` = v_status;
      SET v_rc = ROW_COUNT();
      IF v_rc = 0 THEN
        SET v_code = 'CONFLICT'; SET v_new_seq = NULL;
        SET v_reason = '条件更新 0 行（同 fence 重放收口 ⇒ 第二条 0 行，终态不可覆盖）';
      ELSE
        INSERT INTO mall.ops_diagnosis_event
              (run_id, seq, event_type, agent_id, task_id, payload)
        VALUES (p_run_id, v_new_seq, v_event_type, p_caller_owner, NULL,
                JSON_OBJECT('final_status', p_final_status,
                            'terminal_reason', v_terminal_reason,
                            'snapshot_version', v_snapshot_version));
        SET v_ev_rc = ROW_COUNT();
        SET v_new_fence = v_fence;
        SET v_code = 'FINISHED';
        SET v_reason = CONCAT('终态 ', p_final_status, ' 与终态事件 seq=', v_new_seq, ' 同事务提交');
        SET v_status = p_final_status;
      END IF;
    END IF;
  ELSE
    SET v_code = 'PRECONDITION_FAILED';
    SET v_reason = CONCAT('p_op=', IFNULL(p_op, 'NULL'), ' 只允许 1 领取 / 2 续租 / 3 夺权 / 4 收口 / 5 排队到期收口');
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id,
         v_status AS actual_status, v_owner AS actual_owner, v_lease AS actual_lease_until,
         v_fence AS previous_fence, v_new_fence AS new_fence,
         p_expect_fence AS expect_fence, v_new_seq AS event_seq,
         v_rc AS affected_rows, v_ev_rc AS event_rows,
         v_queue_deadline AS queue_deadline_at, v_started AS started_at,
         v_deadline AS deadline_at, v_convergence AS convergence_deadline_at,
         v_snapshot_version AS snapshot_version,
         CASE v_status WHEN 1 THEN 'QUEUED' WHEN 2 THEN 'RUNNING' WHEN 3 THEN 'DONE'
                       WHEN 4 THEN 'FAILED' WHEN 5 THEN 'INSUFFICIENT_EVIDENCE'
                       WHEN 6 THEN 'CANCELLING' WHEN 7 THEN 'CANCELLED' ELSE NULL END AS status_name;
END$$
DELIMITER ;

-- 🔴 DROP PROCEDURE 会连带删除 mysql.procs_priv 里的 EXECUTE 授权 ⇒ 建完过程必须补回
--    （ops_definer 缺 EXECUTE 时 DEFINER 过程自己都执行不了：实测 1370）
GRANT EXECUTE ON PROCEDURE mall.ops_run_lifecycle TO 'ops_definer'@'%';
GRANT EXECUTE ON PROCEDURE mall.ops_run_lifecycle TO 'ops_writer'@'%';

-- ---------------------------------------------------------------- 5. 回滚（真要回收时手工执行）
-- ALTER TABLE `ops_diagnosis_run`
--   DROP KEY `idx_ops_run_recover`, DROP KEY `idx_ops_run_claim`,
--   DROP COLUMN `convergence_deadline_at`, DROP COLUMN `deadline_at`, DROP COLUMN `started_at`,
--   DROP COLUMN `queue_deadline_at`, DROP COLUMN `plan_generation_reason`,
--   DROP COLUMN `plan_generation_status`, DROP COLUMN `snapshot_version`, DROP COLUMN `terminal_reason`;
-- GRANT UPDATE (hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version)
--   ON mall.ops_diagnosis_run TO 'ops_writer'@'%';
