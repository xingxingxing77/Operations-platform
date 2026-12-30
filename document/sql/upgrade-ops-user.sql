-- =====================================================================
-- upgrade-ops-user.sql — MallOps Autopilot 底座：三账号 + 专用 DEFINER 账户 + 7 过程 + 1 函数
--
-- 来源（唯一真源，逐节抄，⛔ 本文不复制判据以外的内容）：
--   `原数据库设计文档 03` §5（355-491 行，账号授权）
--   `原数据库设计 03` §5.1（492-524 行，受控写入路径 = 7 过程 + 1 函数；🔴 MO-D104-5 由 6 枚扩到 7 枚）
--   `原数据库设计 03` §5.1.1（525-560 行，预算 op 迁移矩阵）
--   `原数据库设计 03` §5.2（561-593 行，授权迁移的强制后置校验）
--   卡片 `旧任务卡 M1-底座-九表与账号.md` 步骤 2 与判据 ①~㉗
--
-- 对象计数（M1 计数与回滚顺序的**唯一口径** = 03 §5.1 前言，⛔ 沿用「3 过程」旧口径）：
--   表 9 枚：在另一份脚本 `document/sql/upgrade-ops-tables.sql`（本脚本不建表）
--   账号 4 枚：`ops_reader` / `ops_writer` / `ops_writer_admin` + 专用定义者 `ops_definer`
--   过程 7 枚：`ops_lock_execution_auth` / `ops_approve_plan` / `ops_plan_transition`
--              / `ops_event_append` / `ops_budget_apply` / `ops_run_lifecycle`
--              / 🔴 `ops_request_cancel`（MO-D104-5，D104 第 5 条 (甲)：活动态取消请求的唯一入口）
--   函数 1 枚：`ops_compute_command_digest`
--   临时对象 2 枚（**用完即 DROP，不在上面的计数里**）：`ops_preflight_tmp` / `ops_priv_executor_tmp`
--
-- 回滚顺序（03 §5.1 前言的逆序清单；先函数后过程、最后撤账号）：
--   1) DROP FUNCTION  mall.ops_compute_command_digest;              -- ⛔ 不能先撤它
--   2) DROP PROCEDURE mall.ops_request_cancel, mall.ops_run_lifecycle, mall.ops_run_append_evidence,
--                     mall.ops_run_draft_plan, mall.ops_detect_upsert_incident, mall.ops_budget_apply, mall.ops_event_append,
--                     mall.ops_plan_transition, mall.ops_approve_plan, mall.ops_lock_execution_auth;
--      （`ops_approve_plan` 体内调用那枚函数 ⇒ 函数必须最后建、最先删）
--   3) DROP USER 'ops_reader'@'%', 'ops_writer'@'%', 'ops_writer_admin'@'%', 'ops_definer'@'%';
--   表 9 枚的回滚见 `upgrade-ops-tables.sql` 头注（逆序 DROP TABLE，登记在 docs/database/schema-changes.md）。
--   临时对象的回滚 = 本脚本 §7 自己 DROP（中途失败手工补：DROP PROCEDURE mall.ops_preflight_tmp, mall.ops_priv_executor_tmp;）
--
-- 口令怎么用（⛔ 任何真实口令不进本文件、不进对话、不进日志；决策 1.0 = 本地安全随机生成）：
--   本文件里四处 `'<运行时注入>'` 是占位符，逐一对应一个会话变量：
--     SET @ops_reader_pwd / @ops_writer_pwd / @ops_writer_admin_pwd / @ops_definer_pwd
--   执行前把这四行替换成真实值（例：`sed -i '/@ops_reader_pwd/s|<运行时注入>|真值|'`，四行各一次），
--   然后：docker exec -i cm-mysql mysql -uroot --comments --default-character-set=utf8mb4 mall < document/sql/upgrade-ops-user.sql
--   ⚠️ 带 `--comments`：mysql 客户端默认剥行注释，剥了之后 `SHOW CREATE PROCEDURE` 读回的定义没有注释（行为不变，只影响核对可读性）。
--   §0 前置断言会检查占位符是否仍未替换：**未替换且账号不存在 ⇒ 当场中止**（⛔ 静默建出一枚口令为字面 `<运行时注入>` 的账号）；
--   未替换但账号已存在 ⇒ 只跳过建号（`CREATE USER IF NOT EXISTS` 不碰口令 ⇒ 幂等重跑不会把在用口令改掉，这是刻意的取舍）。
--
-- 为什么不能整体 `--force`（03 §5 v1.12「有限容错」的落法，实测错误码为证）：
--   `mysql --force` 吞掉**所有**错误继续跑 ⇒ 「表不存在(1146)」「账号不存在」「语法错(1064)」都会被当成"已撤销"，
--   于是"先撤后授"没撤成、脚本照样 exit 0 ⇒ 后置校验那一层就会拿着宽泛授权判绿（03 §5.2 明写 exit 0 不代表授权已生效）。
--   本脚本的容错只给「无此项授权」这一类，且用**实测码**圈定：
--     1141 = 库级/全局「There is no such grant defined for user x on host y」
--     1147 = 表级与列级「… on table 't'」（实测：撤没授过的列、撤不存在的列、撤不存在的**表**、撤不存在的**账号**都落在 1147）
--     1403 = 例程「… on routine 'r'」
--   🔴 正因 1147 也覆盖「表不存在」「账号不存在」，本脚本先把这两类**从容错集里摘出去**：
--     §0 前置断言先证「九表 + 七张交易面白名单表全在」且「四枚账号已由 §1 建出」，任一缺席 ⇒ SIGNAL 中止；
--     走到 REVOKE 阶段时，1147 只可能是「无此项授权」。这条口径不要拿掉。
--   其余任何错误码 ⇒ 处理器 RESIGNAL 原样抛回 ⇒ 脚本当场中止（实测：`GRANT ... ON mall.不存在表` 报 1146 并 exit 1，
--   其后所有语句不再执行 ⇒ "失败即停" 而非 "记账后继续"）。
--
-- 授权顺序（03 §5 v1.11/v1.12：列级授权**不会**限制表级/库级/全局/角色继承的宽泛授权，MySQL 权限是累加的）：
--   §2 账本里 REVOKE 全部排在 GRANT 之前（含一条 `REVOKE ALL PRIVILEGES, GRANT OPTION FROM <账号>` 的净身条款，
--   它把上一版脚本可能留下的宽泛授权整体清零；逐条按列 REVOKE 仍然照 §5 原文保留 —— 表级撤不掉列级，两处字典分开存）。
--
-- 语法纪律：表级与列级授权**分两条 GRANT**（MySQL 按"列清单紧跟其前的那个权限"解析，混一条会授错对象）。
-- 幂等取舍：账号 `CREATE USER IF NOT EXISTS`（不重置口令）；存储对象一律 `DROP ... IF EXISTS` + `CREATE`
--   ⇒ 过程定义可随代码评审重灌（这是"能改"的代价： DROP 会连带 `mysql.procs_priv` 里的 EXECUTE 授权一起消失，
--   所以 §6 的例程授权必须排在 §5 建对象**之后**，且每次重跑都要重授，⛔ 别把手工补授当成"已生效"）。
-- 形态说明：本文件含 `DELIMITER`（mysql 客户端伪指令）⇒ **不能**整份塞给 JDBC/allowMultiQueries
--   （夹具挂载口径见 `旧验收状态台账` §5-Q1，本批未拍板 ⇒ 不碰两份夹具）。
-- =====================================================================

SET NAMES utf8mb4;

-- 🔴 D-M1i-1：口令变量**必须**在 §0 断言之前注入 —— 断言要判「四枚变量是否仍是占位符」。
--    原先四条 SET 排在 §0 的 CALL 之后 ⇒ 断言读到的是 NULL，而 `NULL = '<运行时注入>'` 求值为 NULL
--    （不是 1）⇒ `v_placeholder` 恒为 0 ⇒ **占位符闸恒不触发**（未替换的脚本也能一路跑下去）。
SET @ops_reader_pwd       = '<运行时注入>';   -- ← 替换点 1/4
SET @ops_writer_pwd       = '<运行时注入>';   -- ← 替换点 2/4
SET @ops_writer_admin_pwd = '<运行时注入>';   -- ← 替换点 3/4
SET @ops_definer_pwd      = '<运行时注入>';   -- ← 替换点 4/4（该账户随后 ACCOUNT LOCK，口令永不用于登录）

-- ---------------------------------------------------------------------
-- §0 前置硬断言（把 1146「表不存在」与「账号不存在」两类从"可容错"里摘出去）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_preflight_tmp`;
DELIMITER $$
CREATE PROCEDURE `mall`.`ops_preflight_tmp`()
  SQL SECURITY INVOKER
  COMMENT '临时工装：授权目标表与账号是否齐备；不齐则中止整份脚本'
BEGIN
  DECLARE v_tbl_missing INT DEFAULT 0;
  DECLARE v_biz_missing INT DEFAULT 0;
  DECLARE v_acc_missing INT DEFAULT 0;
  DECLARE v_placeholder INT DEFAULT 0;
  DECLARE v_names VARCHAR(512);

  SELECT COUNT(*) INTO v_tbl_missing
    FROM (SELECT 'ops_incident' AS n UNION ALL SELECT 'ops_incident_evidence' UNION ALL
          SELECT 'ops_diagnosis_run' UNION ALL SELECT 'ops_repair_plan' UNION ALL
          SELECT 'ops_repair_execution' UNION ALL SELECT 'ops_audit_event' UNION ALL
          SELECT 'ops_fault_injection' UNION ALL SELECT 'ops_diagnosis_event' UNION ALL
          SELECT 'ops_reconcile_receipt') need
   WHERE NOT EXISTS (SELECT 1 FROM information_schema.TABLES t
                      WHERE t.TABLE_SCHEMA = 'mall' AND t.TABLE_NAME = need.n);
  IF v_tbl_missing > 0 THEN
    SELECT GROUP_CONCAT(need.n ORDER BY need.n) INTO v_names
      FROM (SELECT 'ops_incident' AS n UNION ALL SELECT 'ops_incident_evidence' UNION ALL
            SELECT 'ops_diagnosis_run' UNION ALL SELECT 'ops_repair_plan' UNION ALL
            SELECT 'ops_repair_execution' UNION ALL SELECT 'ops_audit_event' UNION ALL
            SELECT 'ops_fault_injection' UNION ALL SELECT 'ops_diagnosis_event' UNION ALL
            SELECT 'ops_reconcile_receipt') need
     WHERE NOT EXISTS (SELECT 1 FROM information_schema.TABLES t
                        WHERE t.TABLE_SCHEMA = 'mall' AND t.TABLE_NAME = need.n);
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = '前置断言失败：ops 九表不齐，请先执行 upgrade-ops-tables.sql（缺表见下）';
    -- SIGNAL 之后不会走到这里；v_names 仅用于人工排查时对照
  END IF;

  SELECT COUNT(*) INTO v_biz_missing
    FROM (SELECT 'oms_order' AS n UNION ALL SELECT 'oms_order_item' UNION ALL
          SELECT 'oms_order_operate_history' UNION ALL SELECT 'oms_order_return_apply' UNION ALL
          SELECT 'pms_sku_stock' UNION ALL SELECT 'pms_es_sync_fail_log' UNION ALL
          SELECT 'pms_comment_ai_fail_log') need
   WHERE NOT EXISTS (SELECT 1 FROM information_schema.TABLES t
                      WHERE t.TABLE_SCHEMA = 'mall' AND t.TABLE_NAME = need.n);
  IF v_biz_missing > 0 THEN
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = '前置断言失败：交易面/链路面白名单表缺失（03 §5 的 SELECT 授权目标），⛔ 别用 --force 继续';
  END IF;

  -- [硬] D-M1i-1②：判据**不得引用替换点的哨兵字面量**。原先写 `@ops_reader_pwd = '<运行时注入>'`，
  --   而四个替换点用的正是同一串字面量 ⇒ 替换工装只要做「全局 sed」就会把本处哨兵一起换成真口令，
  --   于是 `P = P` 成立 ⇒ **未替换也会报中止**（误报）；反之只按字节相等判，替换工装写法一变闸就失灵。
  --   改为判「未赋值 / 形如 <…>」：未替换 ⇒ `<运行时注入>` 命中 `LIKE '<%>'`；
  --   精确替换或全局替换后 ⇒ 真口令不命中 ⇒ 不误报。闸与替换工装的写法**解耦**。
  SET v_placeholder = (IF(@ops_reader_pwd IS NULL OR @ops_reader_pwd LIKE '<%>'
                      OR @ops_writer_pwd IS NULL OR @ops_writer_pwd LIKE '<%>'
                      OR @ops_writer_admin_pwd IS NULL OR @ops_writer_admin_pwd LIKE '<%>'
                      OR @ops_definer_pwd IS NULL OR @ops_definer_pwd LIKE '<%>', 1, 0));
  SELECT COUNT(*) INTO v_acc_missing
    FROM (SELECT 'ops_reader' AS n UNION ALL SELECT 'ops_writer' UNION ALL
          SELECT 'ops_writer_admin' UNION ALL SELECT 'ops_definer') need
   WHERE NOT EXISTS (SELECT 1 FROM mysql.user u WHERE u.User = need.n AND u.Host = '%');
  IF v_placeholder = 1 AND v_acc_missing > 0 THEN
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = '前置断言失败：口令占位符 <运行时注入> 未替换且账号尚不存在（决策 1.0：本地生成、Git 排除）';
  END IF;

  SELECT IF(v_placeholder = 1, '占位符未替换（账号已存在 ⇒ 只跳过建号，不重置口令）', '占位符已替换') AS preflight_pwd,
         9 - v_tbl_missing AS preflight_ops_tables,
         7 - v_biz_missing AS preflight_biz_tables,
         4 - v_acc_missing AS preflight_accounts;
END$$
DELIMITER ;

CALL `mall`.`ops_preflight_tmp`();

-- ---------------------------------------------------------------------
-- §0.2 一次性执行器（有限容错的落法；§6 里 DROP）
--   SQL SECURITY INVOKER ⇒ 它不给任何账号扩权，动态语句按调用者（root/DBA）的权限执行
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_priv_executor_tmp`;
DELIMITER $$
CREATE PROCEDURE `mall`.`ops_priv_executor_tmp`(OUT p_applied INT, OUT p_skipped INT)
  SQL SECURITY INVOKER
  COMMENT '临时工装：按账本顺序逐条应用 REVOKE/GRANT；只有「无此项授权」跳过并记账，其余 RESIGNAL 中止'
BEGIN
  DECLARE v_seq INT DEFAULT 1;
  DECLARE v_max INT DEFAULT 0;
  DECLARE v_phase VARCHAR(16);
  DECLARE v_stmt MEDIUMTEXT;
  DECLARE v_errno INT DEFAULT 0;
  DECLARE v_msg MEDIUMTEXT DEFAULT NULL;
  DECLARE v_status VARCHAR(24);
  DECLARE CONTINUE HANDLER FOR SQLEXCEPTION
  BEGIN
    GET DIAGNOSTICS CONDITION 1 v_errno = MYSQL_ERRNO, v_msg = MESSAGE_TEXT;
    IF v_errno IN (1141, 1147, 1403) THEN
      SET v_status = 'SKIP_NO_SUCH_GRANT';
    ELSE
      RESIGNAL;
    END IF;
  END;

  SELECT MAX(seq) INTO v_max FROM ops_priv_ledger;
  SET p_applied = 0;
  SET p_skipped = 0;
  WHILE v_seq <= v_max DO
    SELECT phase, stmt INTO v_phase, v_stmt FROM ops_priv_ledger WHERE seq = v_seq;
    IF v_phase IS NOT NULL AND v_stmt IS NOT NULL THEN
      SET v_errno = 0; SET v_msg = NULL; SET v_status = 'OK';
      SET @dyn = v_stmt;
      PREPARE st FROM @dyn;
      EXECUTE st;
      DEALLOCATE PREPARE st;
      IF v_status = 'SKIP_NO_SUCH_GRANT' THEN
        SET p_skipped = p_skipped + 1;
      ELSE
        SET v_status = IF(v_phase = 'revoke', 'REVOKED', IF(v_phase = 'grant', 'GRANTED', 'DONE'));
        SET p_applied = p_applied + 1;
      END IF;
      UPDATE ops_priv_ledger SET status = v_status, errno = v_errno, errmsg = v_msg WHERE seq = v_seq;
    END IF;
    SET v_seq = v_seq + 1;
  END WHILE;
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- §1 四枚账号（口令走会话变量、动态拼、用完立刻丢弃；形制照 upgrade-ai-readonly-user.sql:29-38）
--   🔴 四条 `SET @ops_*_pwd` 已上移到 §0 之前（D-M1i-1：占位符断言必须先读到它们）
-- ---------------------------------------------------------------------
SET @sql = CONCAT("CREATE USER IF NOT EXISTS 'ops_reader'@'%' IDENTIFIED BY '", @ops_reader_pwd, "'");
PREPARE st FROM @sql; EXECUTE st; DEALLOCATE PREPARE st;
SET @sql = CONCAT("CREATE USER IF NOT EXISTS 'ops_writer'@'%' IDENTIFIED BY '", @ops_writer_pwd, "'");
PREPARE st FROM @sql; EXECUTE st; DEALLOCATE PREPARE st;
SET @sql = CONCAT("CREATE USER IF NOT EXISTS 'ops_writer_admin'@'%' IDENTIFIED BY '", @ops_writer_admin_pwd, "'");
PREPARE st FROM @sql; EXECUTE st; DEALLOCATE PREPARE st;
SET @sql = CONCAT("CREATE USER IF NOT EXISTS 'ops_definer'@'%' IDENTIFIED BY '", @ops_definer_pwd, "'");
PREPARE st FROM @sql; EXECUTE st; DEALLOCATE PREPARE st;

SET @ops_reader_pwd = NULL; SET @ops_writer_pwd = NULL;
SET @ops_writer_admin_pwd = NULL; SET @ops_definer_pwd = NULL; SET @sql = NULL;

-- ---------------------------------------------------------------------
-- §2 授权账本：先 REVOKE 后 GRANT（03 §5 v1.11/v1.12）
--   账本是 TEMPORARY 表 ⇒ 不进九表口径、会话结束自动消失；§4 一次 CALL 按 seq 顺序逐条应用并回写结果，
--   §4 末尾 SELECT 出来的就是「每条 REVOKE 的结果（撤销成功／本就不存在／失败）逐行落盘」。
-- ---------------------------------------------------------------------
DROP TEMPORARY TABLE IF EXISTS `mall`.`ops_priv_ledger`;
CREATE TEMPORARY TABLE `mall`.`ops_priv_ledger` (
  seq INT PRIMARY KEY AUTO_INCREMENT,
  phase VARCHAR(16) NOT NULL,
  tag VARCHAR(24) NOT NULL,
  stmt MEDIUMTEXT NOT NULL,
  status VARCHAR(24) NULL,
  errno INT NULL,
  errmsg MEDIUMTEXT NULL,
  ran_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);

-- ① 净身条款：三枚运行账号 + 定义者账户的全部既有授权先清零（含库级/全局/表级/列级/例程级）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('revoke', 'R-00a', "REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'ops_reader'@'%'"),
 ('revoke', 'R-00b', "REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'ops_writer'@'%'"),
 ('revoke', 'R-00c', "REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-00d', "REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'ops_definer'@'%'");

-- ② 03 §5 逐条 REVOKE（v1.11~v1.16 累积；照抄不省略）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('revoke', 'R-01', "REVOKE INSERT ON mall.ops_repair_plan FROM 'ops_writer'@'%'"),
 ('revoke', 'R-70', "REVOKE INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by) ON mall.ops_repair_plan FROM 'ops_writer'@'%'"),
 ('revoke', 'R-02', "REVOKE INSERT (approved_by, approved_at, approved_command_digest, approval_eligible) ON mall.ops_repair_plan FROM 'ops_writer'@'%'"),
 ('revoke', 'R-03', "REVOKE UPDATE ON mall.ops_repair_plan FROM 'ops_writer'@'%'"),
 ('revoke', 'R-04', "REVOKE INSERT ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-05', "REVOKE INSERT ON mall.ops_diagnosis_event FROM 'ops_writer'@'%'"),
 ('revoke', 'R-06', "REVOKE INSERT ON mall.ops_diagnosis_event FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-07', "REVOKE UPDATE ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-08', "REVOKE UPDATE (budget_limit, budget_reserved, budget_settled, last_event_seq) ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-09', "REVOKE UPDATE (worker_owner, lease_until, heartbeat_at, fence, status) ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-10', "REVOKE UPDATE (finished_at) ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-69', "REVOKE UPDATE (hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version) ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-11', "REVOKE INSERT (status, budget_limit, budget_reserved, budget_settled, budget_overrun, budget_currency, last_event_seq, fence, worker_owner, lease_until, heartbeat_at, finished_at, active_incident) ON mall.ops_diagnosis_run FROM 'ops_writer'@'%'"),
 ('revoke', 'R-12', "REVOKE UPDATE (event_class, reservation_id, budget_event_kind, price_table_version, fx_rate_version) ON mall.ops_diagnosis_event FROM 'ops_writer'@'%'"),
 ('revoke', 'R-13', "REVOKE INSERT (event_class, reservation_id, budget_event_kind, price_table_version, fx_rate_version) ON mall.ops_diagnosis_event FROM 'ops_writer'@'%'"),
 ('revoke', 'R-14', "REVOKE INSERT, UPDATE ON mall.ops_incident FROM 'ops_writer'@'%'"),
 ('revoke', 'R-15', "REVOKE INSERT (status, fingerprint_active, resolved_at) ON mall.ops_incident FROM 'ops_writer'@'%'"),
 ('revoke', 'R-16', "REVOKE UPDATE, DELETE ON mall.ops_diagnosis_event FROM 'ops_writer'@'%'"),
 ('revoke', 'R-17', "REVOKE UPDATE, DELETE ON mall.ops_audit_event FROM 'ops_writer'@'%'"),
 ('revoke', 'R-18', "REVOKE UPDATE, DELETE ON mall.ops_incident_evidence FROM 'ops_writer'@'%'"),
 ('revoke', 'R-19', "REVOKE UPDATE, DELETE ON mall.ops_incident_evidence FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-20', "REVOKE INSERT, UPDATE, DELETE ON mall.ops_repair_execution FROM 'ops_writer'@'%'"),
 ('revoke', 'R-21', "REVOKE UPDATE ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-22', "REVOKE UPDATE (status, approved_by, approved_at, approved_command_digest) ON mall.ops_repair_plan FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-23', "REVOKE UPDATE (approval_eligible) ON mall.ops_repair_plan FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-24', "REVOKE UPDATE (plan_id, plan_version, order_id, action, params_snapshot, params_digest, preconditions_snapshot, idempotency_key) ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-25', "REVOKE UPDATE (fence, status, outcome_code, finished_at, recovery_owner, recovery_lease_until, precheck_result, before_state, after_state, verify_result, error_code, error_msg) ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-26', "REVOKE SELECT, INSERT, UPDATE, DELETE ON mall.ops_audit_event FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-27', "REVOKE INSERT, UPDATE ON mall.ops_incident FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-28', "REVOKE INSERT (status, fingerprint_active) ON mall.ops_incident FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-29', "REVOKE INSERT ON mall.ops_repair_plan FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-30', "REVOKE INSERT (status, approval_eligible, approved_by, approved_at, approved_command_digest, plan_active) ON mall.ops_repair_plan FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-31', "REVOKE INSERT ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-32', "REVOKE INSERT (status, fence) ON mall.ops_repair_execution FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-33', "REVOKE UPDATE, DELETE ON mall.ops_reconcile_receipt FROM 'ops_writer'@'%'"),
 ('revoke', 'R-34', "REVOKE UPDATE, DELETE ON mall.ops_reconcile_receipt FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-35', "REVOKE INSERT, UPDATE, DELETE ON mall.ops_reconcile_receipt FROM 'ops_writer'@'%'"),
 ('revoke', 'R-36', "REVOKE INSERT, UPDATE, DELETE ON mall.ops_reconcile_receipt FROM 'ops_writer_admin'@'%'");

-- ③ 红线自查：业务表写权限对两枚写账号显式撤过（Agent 不碰业务库写；v1.5 拆分 + 8.46 (b)）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('revoke', 'R-40', "REVOKE INSERT, UPDATE, DELETE ON mall.oms_order FROM 'ops_writer'@'%'"),
 ('revoke', 'R-41', "REVOKE INSERT, UPDATE, DELETE ON mall.oms_order FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-42', "REVOKE INSERT, UPDATE, DELETE ON mall.oms_order_return_apply FROM 'ops_writer'@'%'"),
 ('revoke', 'R-43', "REVOKE INSERT, UPDATE, DELETE ON mall.oms_order_return_apply FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-44', "REVOKE INSERT, UPDATE, DELETE ON mall.pms_sku_stock FROM 'ops_writer'@'%'"),
 ('revoke', 'R-45', "REVOKE INSERT, UPDATE, DELETE ON mall.pms_sku_stock FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-46', "REVOKE INSERT, UPDATE, DELETE ON mall.oms_order_operate_history FROM 'ops_writer'@'%'"),
 ('revoke', 'R-47', "REVOKE INSERT, UPDATE, DELETE ON mall.oms_order_operate_history FROM 'ops_writer_admin'@'%'");

-- ④ 例程 EXECUTE 先撤（幂等重跑；此刻例程可能还不存在 ⇒ 实测报 1403 = 无此项授权 ⇒ 跳过并记账）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('revoke', 'R-50', "REVOKE EXECUTE ON PROCEDURE mall.ops_lock_execution_auth FROM 'ops_reader'@'%'"),
 ('revoke', 'R-51', "REVOKE EXECUTE ON PROCEDURE mall.ops_lock_execution_auth FROM 'ops_writer'@'%'"),
 ('revoke', 'R-52', "REVOKE EXECUTE ON PROCEDURE mall.ops_lock_execution_auth FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-53', "REVOKE EXECUTE ON PROCEDURE mall.ops_approve_plan FROM 'ops_writer'@'%'"),
 ('revoke', 'R-54', "REVOKE EXECUTE ON PROCEDURE mall.ops_approve_plan FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-55', "REVOKE EXECUTE ON PROCEDURE mall.ops_plan_transition FROM 'ops_writer'@'%'"),
 ('revoke', 'R-56', "REVOKE EXECUTE ON PROCEDURE mall.ops_plan_transition FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-57', "REVOKE EXECUTE ON PROCEDURE mall.ops_event_append FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-58', "REVOKE EXECUTE ON PROCEDURE mall.ops_budget_apply FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-59', "REVOKE EXECUTE ON PROCEDURE mall.ops_run_lifecycle FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-60', "REVOKE EXECUTE ON FUNCTION mall.ops_compute_command_digest FROM 'ops_reader'@'%'"),
 ('revoke', 'R-61', "REVOKE EXECUTE ON FUNCTION mall.ops_compute_command_digest FROM 'ops_writer'@'%'"),
 ('revoke', 'R-62', "REVOKE EXECUTE ON FUNCTION mall.ops_compute_command_digest FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-63', "REVOKE CREATE ROUTINE, ALTER ROUTINE ON mall.* FROM 'ops_writer'@'%'"),
 ('revoke', 'R-64', "REVOKE CREATE ROUTINE, ALTER ROUTINE ON mall.* FROM 'ops_writer_admin'@'%'"),
 ('revoke', 'R-65', "REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_reader'@'%'"),
 ('revoke', 'R-66', "REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_writer'@'%'"),
 ('revoke', 'R-67', "REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_writer_admin'@'%'");

-- ⑥ 幂等重跑：把 D104-PRIV 的列级 SELECT 来源先撤干净（MO-D104-PRIV，2026-10-17）
--    🔴 按**列名**撤：表级 `REVOKE SELECT ON mall.oms_order` 不撤列级授权（M1 十轮 ⑩ 实测的同一陷阱，
--      那边是 UPDATE、这边是 SELECT）；此刻没授过 ⇒ 1141「无此项授权」落进容错集并记账。
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('revoke', 'R-68', "REVOKE SELECT (id, order_sn) ON mall.oms_order FROM 'ops_writer_admin'@'%'");

-- ⑤ GRANT 阶段（03 §5 逐条；表级与列级分两条）
-- ops_reader：白名单表级 SELECT（不给整库，最小暴露）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-01', "GRANT SELECT ON mall.ops_incident TO 'ops_reader'@'%'"),
 ('grant', 'G-02', "GRANT SELECT ON mall.ops_incident_evidence TO 'ops_reader'@'%'"),
 ('grant', 'G-03', "GRANT SELECT ON mall.ops_diagnosis_run TO 'ops_reader'@'%'"),
 ('grant', 'G-04', "GRANT SELECT ON mall.ops_fault_injection TO 'ops_reader'@'%'"),
 ('grant', 'G-05', "GRANT SELECT ON mall.oms_order TO 'ops_reader'@'%'"),
 ('grant', 'G-06', "GRANT SELECT ON mall.oms_order_item TO 'ops_reader'@'%'"),
 ('grant', 'G-07', "GRANT SELECT ON mall.oms_order_operate_history TO 'ops_reader'@'%'"),
 ('grant', 'G-08', "GRANT SELECT ON mall.oms_order_return_apply TO 'ops_reader'@'%'"),
 ('grant', 'G-09', "GRANT SELECT ON mall.pms_sku_stock TO 'ops_reader'@'%'"),
 ('grant', 'G-10', "GRANT SELECT ON mall.pms_es_sync_fail_log TO 'ops_reader'@'%'"),
 ('grant', 'G-11', "GRANT SELECT ON mall.pms_comment_ai_fail_log TO 'ops_reader'@'%'"),
 -- 🔴 MO-M2d（2026-10-19 用户拍板推翻 Q4(乙)）：检测档 C-2/D-3/D-5 补 SQL 所需的三表 SELECT
 --    （D92 第十四轮；翻案 = REVOKE 这三条，三格规则须同步退回 needs_grant）
 ('grant', 'G-98', "GRANT SELECT ON mall.sms_coupon_history TO 'ops_reader'@'%'"),
 ('grant', 'G-99', "GRANT SELECT ON mall.ums_member TO 'ops_reader'@'%'"),
 ('grant', 'G-100', "GRANT SELECT ON mall.ums_integration_change_history TO 'ops_reader'@'%'");

-- ops_writer = mall-ai 专用（检测/诊断/计划起草；⛔ 无 plan 的 UPDATE、无 execution 任何权限）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-20', "GRANT INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source) ON mall.ops_incident TO 'ops_writer'@'%'"),
 ('grant', 'G-21', "GRANT UPDATE (last_seen_at, detect_count) ON mall.ops_incident TO 'ops_writer'@'%'"),
 -- 🔴 MO-M3d（D92 第四轮）授权修缺：MySQL 的 UPDATE 还要**读 WHERE 列**的 SELECT，而 G-21 只授了 UPDATE
 --    ⇒ 真账号实测归并报 `1143 SELECT ... for column 'fingerprint'`（G-21 因此不可用）。补三列 SELECT，⛔ 不放开整表；
 --    三列 = WHERE 的 fingerprint/status + **SET 自读的 detect_count**（`detect_count = detect_count + 1` 的读取侧也要 SELECT；
 --    首发只补两列后仍报 `1143 ... for column 'detect_count'`，同轮补第三列）。
 --    「读得到 ≠ 写得动」：status 的 Insert/Update 仍是 absent（下表三行 present 就是阳性对照）。
 ('grant', 'G-52', "GRANT SELECT (fingerprint, status, detect_count) ON mall.ops_incident TO 'ops_writer'@'%'"),
 ('grant', 'G-22', "GRANT SELECT, INSERT ON mall.ops_incident_evidence TO 'ops_writer'@'%'"),
 ('grant', 'G-23', "GRANT SELECT ON mall.ops_diagnosis_run TO 'ops_writer'@'%'"),
 ('grant', 'G-24', "GRANT INSERT (incident_id, hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version) ON mall.ops_diagnosis_run TO 'ops_writer'@'%'"),
 -- 🔴 补课线 L0a（2026-10-24）：G-25 已撤 —— 内容列不再由 ops_writer 直写，
 --    唯一写入路径是 ops_run_lifecycle op=4 的终态快照（同事务落内容+状态+终态事件）。
 --    保留此注释是为了让「为什么这里少一行」在现读时可见，⛔ 不要把 G-25 加回来。
 ('grant', 'G-26', "GRANT SELECT ON mall.ops_diagnosis_event TO 'ops_writer'@'%'"),
 ('grant', 'G-27', "GRANT INSERT (run_id, seq, event_type, agent_id, task_id, payload) ON mall.ops_diagnosis_event TO 'ops_writer'@'%'"),
 ('grant', 'G-28', "GRANT SELECT ON mall.ops_repair_plan TO 'ops_writer'@'%'"),
 -- 🔴 补课线 L0a-2（2026-10-24）：G-29 已撤 —— 草稿只能经 ops_run_draft_plan（EXECUTE），
 --    ⛔ 不要把直接 INSERT 加回来（那会绕过 run/owner/fence 与 incident 绑定）。
 ('grant', 'G-30', "GRANT SELECT, INSERT ON mall.ops_audit_event TO 'ops_writer'@'%'"),
 ('grant', 'G-31', "GRANT SELECT, INSERT, UPDATE ON mall.ops_fault_injection TO 'ops_writer'@'%'");

-- ops_writer_admin = mall-admin 专用（计划状态机经过程、执行记录、关单；对 plan 既无 UPDATE 也无 INSERT）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-40', "GRANT SELECT ON mall.ops_incident TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-41', "GRANT INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source) ON mall.ops_incident TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-42', "GRANT UPDATE (status, resolved_at) ON mall.ops_incident TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-43', "GRANT SELECT, INSERT ON mall.ops_incident_evidence TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-44', "GRANT SELECT ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-45', "GRANT SELECT ON mall.ops_repair_plan TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-46', "GRANT SELECT ON mall.ops_repair_execution TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-47', "GRANT INSERT (plan_id, plan_version, order_id, action, params_digest, params_snapshot, preconditions_snapshot, idempotency_key, precheck_result) ON mall.ops_repair_execution TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-48', "GRANT UPDATE (status, outcome_code, fence, recovery_owner, recovery_lease_until, precheck_result, before_state, after_state, verify_result, error_code, error_msg, finished_at) ON mall.ops_repair_execution TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-49', "GRANT SELECT, INSERT ON mall.ops_audit_event TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-50', "GRANT SELECT ON mall.ops_diagnosis_event TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-51', "GRANT SELECT, INSERT, UPDATE ON mall.ops_fault_injection TO 'ops_writer_admin'@'%'");

-- 定义者账户：只按过程实际需要给（03 §5 v1.9 三条之①「独立且最小权限」）
-- 🔴 实测：`SELECT ... FOR UPDATE` 除表级 SELECT 外还需 UPDATE/DELETE/LOCK TABLES 之一 ⇒ 给**列级 UPDATE** 即可（已实测够）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-60', "GRANT SELECT, UPDATE (status, approved_by, approved_at, approved_command_digest, approval_eligible) ON mall.ops_repair_plan TO 'ops_definer'@'%'"),
 ('grant', 'G-61', "GRANT SELECT, UPDATE (hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version, status, finished_at, worker_owner, lease_until, heartbeat_at, fence, last_event_seq, budget_limit, budget_currency, budget_reserved, budget_settled, budget_overrun, queue_deadline_at, started_at, deadline_at, convergence_deadline_at, terminal_reason, snapshot_version, plan_generation_status, plan_generation_reason) ON mall.ops_diagnosis_run TO 'ops_definer'@'%'"),
 ('grant', 'G-62', "GRANT SELECT, INSERT ON mall.ops_diagnosis_event TO 'ops_definer'@'%'"),
 ('grant', 'G-63', "GRANT SELECT, INSERT ON mall.ops_audit_event TO 'ops_definer'@'%'"),
 ('grant', 'G-101', "GRANT SELECT, INSERT (incident_id, source_type, reference_id, payload, observed_at, collected_by) ON mall.ops_incident_evidence TO 'ops_definer'@'%'"),
 ('grant', 'G-102', "GRANT SELECT, INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by) ON mall.ops_repair_plan TO 'ops_definer'@'%'"),
 ('grant', 'G-103', "GRANT EXECUTE ON PROCEDURE mall.ops_run_append_evidence TO 'ops_definer'@'%'"),
 ('grant', 'G-104', "GRANT EXECUTE ON PROCEDURE mall.ops_run_draft_plan TO 'ops_definer'@'%'"),
 ('grant', 'G-105', "GRANT SELECT, INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source), UPDATE (last_seen_at, detect_count) ON mall.ops_incident TO 'ops_definer'@'%'"),
 ('grant', 'G-106', "GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_definer'@'%'"),
 ('grant', 'G-107', "GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_writer'@'%'"),
 ('grant', 'G-108', "GRANT SELECT, INSERT, UPDATE ON mall.ops_detect_cursor TO 'ops_writer'@'%'"),
 ('grant', 'G-109', "GRANT SELECT ON mall.ops_detect_cursor TO 'ops_reader'@'%'"),
-- 🔴 L1b/L1d/L1f（2026-10-24）：三张新表的最小读面；观察快照只有采集器（ops_writer）能写。
--    事实与消息尝试的写入者是业务进程本身（portal 用 mall_portal），⛔ 不给 ops_writer 写这两张表——
--    否则检测器就能凭空造「业务已成功」的事实。
 ('grant', 'G-110', "GRANT SELECT ON mall.ops_trade_fact TO 'ops_reader'@'%'"),
 ('grant', 'G-111', "GRANT SELECT ON mall.ops_message_attempt TO 'ops_reader'@'%'"),
 ('grant', 'G-112', "GRANT SELECT ON mall.ops_observation_snapshot TO 'ops_reader'@'%'"),
 ('grant', 'G-113', "GRANT SELECT, INSERT ON mall.ops_observation_snapshot TO 'ops_writer'@'%'"),
 ('grant', 'G-114', "GRANT SELECT ON mall.ops_trade_fact TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-115', "GRANT SELECT ON mall.ops_message_attempt TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-116', "GRANT SELECT ON mall.ops_observation_snapshot TO 'ops_writer_admin'@'%'"),
-- 🔴 L4c（2026-10-24）：任务运行账。只有 writer 可写（作业自己上报心跳），reader/admin 只读。
 ('grant', 'G-117', "GRANT SELECT, INSERT, UPDATE ON mall.ops_job_heartbeat TO 'ops_writer'@'%'"),
 ('grant', 'G-118', "GRANT SELECT ON mall.ops_job_heartbeat TO 'ops_reader'@'%'"),
 ('grant', 'G-119', "GRANT SELECT ON mall.ops_job_heartbeat TO 'ops_writer_admin'@'%'"),
-- 🔴 L1a（2026-10-24）：证据补偿队列。队列由检测器（ops_writer）读写——幂等 evidence_key 入队、
--    批量认领补齐、attempts/状态推进；reader/admin 只读（pending/failed 可查询、供告警）。
 ('grant', 'G-120', "GRANT SELECT, INSERT, UPDATE ON mall.ops_evidence_backlog TO 'ops_writer'@'%'"),
 ('grant', 'G-121', "GRANT SELECT ON mall.ops_evidence_backlog TO 'ops_reader'@'%'"),
 ('grant', 'G-122', "GRANT SELECT ON mall.ops_evidence_backlog TO 'ops_writer_admin'@'%'"),
-- 🔴 L1c（2026-10-25）：跨 trace 关联表。业务进程与采集器用 ops_writer 追加（只增不改），
--    reader/admin 只读；⛔ 不给 UPDATE/DELETE —— 关系行是证据，不允许被改写。
 ('grant', 'G-123', "GRANT SELECT, INSERT ON mall.ops_trace_link TO 'ops_writer'@'%'"),
 ('grant', 'G-124', "GRANT SELECT ON mall.ops_trace_link TO 'ops_reader'@'%'"),
 ('grant', 'G-125', "GRANT SELECT ON mall.ops_trace_link TO 'ops_writer_admin'@'%'"),
-- 🔴 P3-2（2026-11-21）：告警发件箱。ops_writer 写入与分发状态推进（SELECT/INSERT/UPDATE），
--    reader/admin 只读（审计可查）；⛔ 不给 DELETE —— 发件箱行是审计账，只增改状态。
 ('grant', 'G-126', "GRANT SELECT, INSERT, UPDATE ON mall.ops_alert_outbox TO 'ops_writer'@'%'"),
 ('grant', 'G-127', "GRANT SELECT ON mall.ops_alert_outbox TO 'ops_reader'@'%'"),
 ('grant', 'G-128', "GRANT SELECT ON mall.ops_alert_outbox TO 'ops_writer_admin'@'%'"),
-- 🔴 P5-1（2026-11-23）：观测 trace span。ops_writer 跑派生器 UPSERT（SELECT/INSERT/UPDATE），
--    reader/admin 只读（waterfall 展示面）；⛔ 不给 DELETE —— 重派生按 (trace_kind,trace_id) 整组
--    UPSERT 覆盖，删行即毁派生审计。
 ('grant', 'G-129', "GRANT SELECT, INSERT, UPDATE ON mall.ops_trace_span TO 'ops_writer'@'%'"),
 ('grant', 'G-130', "GRANT SELECT ON mall.ops_trace_span TO 'ops_reader'@'%'"),
 ('grant', 'G-131', "GRANT SELECT ON mall.ops_trace_span TO 'ops_writer_admin'@'%'"),
-- 🔴 mall-ai 共享限流桶（2026-12-06）：ops_writer 计数自增与有界清理（SELECT/INSERT/UPDATE/DELETE），
--    reader/admin 只读（运维可查当前窗口用量）；DELETE 只服务旧窗口清理，⛔ 不删当前窗口行。
 ('grant', 'G-132', "GRANT SELECT, INSERT, UPDATE, DELETE ON mall.ops_ai_rate_bucket TO 'ops_writer'@'%'"),
 ('grant', 'G-133', "GRANT SELECT ON mall.ops_ai_rate_bucket TO 'ops_reader'@'%'"),
 ('grant', 'G-134', "GRANT SELECT ON mall.ops_ai_rate_bucket TO 'ops_writer_admin'@'%'"),
-- 🔴 E-P2（2026-12-17）：事件负责人指派口（POST /ops/incidents/{incidentNo}/assign）的最小授权。
--    G-135 只多 owner_admin_id 的列级 UPDATE（title 等仍被 G-42 边界拒绝）；
--    G-136 只为负责人展示名读 ums_admin 三列（id/username/nick_name），⛔ password/email/icon 等无关列。
 ('grant', 'G-135', "GRANT UPDATE (owner_admin_id) ON mall.ops_incident TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-136', "GRANT SELECT (id, username, nick_name) ON mall.ums_admin TO 'ops_reader'@'%', 'ops_writer_admin'@'%'"),
-- 🔴 E-P5（2026-12-17）：人工报障可选 domain_override 列级 INSERT（不改 G-41 原文；G-41 仍管其余九列）。
--    检测器 ops_writer 不写该列；G-137 只授 INSERT，不授 UPDATE。
 ('grant', 'G-137', "GRANT INSERT (domain_override) ON mall.ops_incident TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-64', "GRANT SELECT, UPDATE (fence) ON mall.ops_repair_execution TO 'ops_definer'@'%'");

-- 🔴 AG-P2（2026-12-30）：质量账本误报原因聚合（`GET /ops/quality/ledger` 的 false_positive_by_reason）走
--    ops_reader 只读连接读 `ops_audit_event`；此前该表只授 writer/admin/definer，reader 读会被 1142 拒。
--    只补表级 SELECT（只读；⛔ 不给 INSERT/UPDATE/DELETE，误报审计仍只由 admin/writer 写）。
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-138', "GRANT SELECT ON mall.ops_audit_event TO 'ops_reader'@'%'");

-- 🔴 实测坑（必须留在脚本里）：例程的**定义者自己**也要 EXECUTE，否则任何调用者（含 root）都报 1370
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-70', "GRANT EXECUTE ON PROCEDURE mall.ops_lock_execution_auth TO 'ops_definer'@'%'"),
 ('grant', 'G-71', "GRANT EXECUTE ON PROCEDURE mall.ops_approve_plan TO 'ops_definer'@'%'"),
 ('grant', 'G-72', "GRANT EXECUTE ON PROCEDURE mall.ops_plan_transition TO 'ops_definer'@'%'"),
 ('grant', 'G-73', "GRANT EXECUTE ON PROCEDURE mall.ops_event_append TO 'ops_definer'@'%'"),
 ('grant', 'G-74', "GRANT EXECUTE ON PROCEDURE mall.ops_budget_apply TO 'ops_definer'@'%'"),
 ('grant', 'G-75', "GRANT EXECUTE ON PROCEDURE mall.ops_run_lifecycle TO 'ops_definer'@'%'"),
 ('grant', 'G-76', "GRANT EXECUTE ON FUNCTION mall.ops_compute_command_digest TO 'ops_definer'@'%'"),
 ('grant', 'G-77', "GRANT EXECUTE ON PROCEDURE mall.ops_request_cancel TO 'ops_definer'@'%'");

-- 🔴 运行账号的 EXECUTE（03 §5 原文 414/415/420/464/465 行；上一棒半截脚本只有 §2 ④ 的逐条 REVOKE、
--   没有这五条 GRANT ⇒ 授权迁移会把「唯一合法写入入口」一起撤干净：mall-ai 调不动 ops_run_lifecycle/
--   ops_event_append/ops_budget_apply（run 没有领取路径、序号没有出口），mall-admin 调不动
--   ops_approve_plan/ops_plan_transition（计划状态机彻底没有写口），正是 v1.15④/v1.16① 反复点名的
--   「权限收紧之后没留合法出口」那一类缺陷。本批按 §5 原文补齐，⛔ 不改 §2 既有任何一行。）
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-80', "GRANT EXECUTE ON PROCEDURE mall.ops_event_append TO 'ops_writer'@'%'"),
 ('grant', 'G-81', "GRANT EXECUTE ON PROCEDURE mall.ops_run_lifecycle TO 'ops_writer'@'%'"),
 ('grant', 'G-82', "GRANT EXECUTE ON PROCEDURE mall.ops_budget_apply TO 'ops_writer'@'%'"),
 ('grant', 'G-83', "GRANT EXECUTE ON PROCEDURE mall.ops_approve_plan TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-84', "GRANT EXECUTE ON PROCEDURE mall.ops_plan_transition TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-86', "GRANT EXECUTE ON PROCEDURE mall.ops_request_cancel TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-88', "GRANT EXECUTE ON PROCEDURE mall.ops_run_append_evidence TO 'ops_writer'@'%'"),
 ('grant', 'G-89', "GRANT EXECUTE ON PROCEDURE mall.ops_run_draft_plan TO 'ops_writer'@'%'");

-- 🔴 MO-M5e（D92 第五轮）授权修缺：卡 M5 步骤 4「Controller 只建 run 记录」需要 mall-admin 对
--   `ops_diagnosis_run` 有 INSERT，而 G-44 只给了 SELECT ⇒ admin 侧无人持有建 run 的通道
--   （与 G-80~G-84 同族的「收紧之后没留合法入口」，只是这次缺在 admin 侧）。补列级 INSERT，
--   清单**镜像 G-24 八列**；⛔ 不含 `status`（新 run 只能取 DDL 默认 1 QUEUED）/ `fence` /
--   三件租约列 / 预算四列 / `last_event_seq`——那几列的合法入口仍是 `ops_run_lifecycle` 与
--   `ops_budget_apply`，既有收紧面一点不动（负向读数为证：INSERT 显式带 status/预算 ⇒ 1143）。
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-85', "GRANT INSERT (incident_id, trace_id, hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version, queue_deadline_at, convergence_deadline_at) ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%'");

-- 🔴 MO-D104-PRIV（D92 第十一轮）：人工报障口解析 `order_sn` 要读 `oms_order`，而 G-40~G-51 只覆盖
--   `ops_*` 表 ⇒ 真账号实测 1142（「权限收紧之后没留合法读口」，与 G-52/G-85 同族，方向是读）。
--   只授**报障口的真实读面**：`SELECT id ... WHERE order_sn=?` ⇒ `id`（选择列）+ `order_sn`（WHERE 列）；
--   ⛔ 不给表级 SELECT、⛔ 不给 `SELECT *`/全列 —— 反向判据 = 同一张表的 `member_username` 仍 1143（IT 承重）。
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-87', "GRANT SELECT (id, order_sn) ON mall.oms_order TO 'ops_writer_admin'@'%'");

-- 🔴 MO-M12wf-2（D92 第十三轮，2026-10-19）：M12 工作流两表的授权面（表由 MO-M12wf 建）。
--   口径：reader 只读；writer 两表 INSERT + **列级** UPDATE（⛔ 不给表级 UPDATE，⛔ 任何账号无 DELETE
--   —— 步骤账只增不删）；writer_admin 只读（与 execution 同档：admin 不写状态）；definer 供将来的受控过程用。
--   ⛔ 不动 G-40~G-87 任何一行。
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-88', "GRANT SELECT ON mall.ops_workflow_run TO 'ops_reader'@'%'"),
 ('grant', 'G-89', "GRANT SELECT ON mall.ops_workflow_step TO 'ops_reader'@'%'"),
 ('grant', 'G-90', "GRANT INSERT ON mall.ops_workflow_run TO 'ops_writer'@'%'"),
 ('grant', 'G-91', "GRANT INSERT ON mall.ops_workflow_step TO 'ops_writer'@'%'"),
 ('grant', 'G-92', "GRANT UPDATE (status, current_step, outcome_code, recovery_owner, recovery_lease_until, fence, finished_at) ON mall.ops_workflow_run TO 'ops_writer'@'%'"),
 ('grant', 'G-93', "GRANT UPDATE (status, verify_result, outcome_code, error_code, error_msg, started_at, finished_at, plan_id, execution_id) ON mall.ops_workflow_step TO 'ops_writer'@'%'"),  -- 🔴 MO-M12wf-4b 补 plan_id/execution_id：步行与计划/执行行互链的唯一合法写入点
 ('grant', 'G-94', "GRANT SELECT ON mall.ops_workflow_run TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-95', "GRANT SELECT ON mall.ops_workflow_step TO 'ops_writer_admin'@'%'"),
 ('grant', 'G-96', "GRANT SELECT, INSERT, UPDATE ON mall.ops_workflow_run TO 'ops_definer'@'%'"),
 ('grant', 'G-97', "GRANT SELECT, INSERT, UPDATE ON mall.ops_workflow_step TO 'ops_definer'@'%'");

-- 🔴 MO-F4bw3（2026-10-19 真机发现，前端工作流/SSE 验证轮）：两条**运行面读口**缺口。
--   ① 诊断 SSE（`GET /ops/diagnosis/{runId}/events`）用 `ops_reader` 读 `ops_diagnosis_event`，而 G-01~G-11
--      没有这张表、G-26 只给了 writer ⇒ 真账号 1142「SELECT command denied」。
--   ② 工作流 `tick` 复用 `runner.tick`，它用 **writer 连接**读回 run/step 状态，而 G-90/G-91 只给 INSERT、
--      G-92/G-93 只给列级 UPDATE ⇒ 真账号 tick 回 503 `WORKFLOW_DB_UNAVAILABLE`。
--   两条都是「权限收紧之后没留合法读口」（与 G-52/G-85/G-87 同族）；只补 SELECT，⛔ 不放开任何写面。
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('grant', 'G-98', "GRANT SELECT ON mall.ops_diagnosis_event TO 'ops_reader'@'%'"),
 ('grant', 'G-99', "GRANT SELECT ON mall.ops_workflow_run TO 'ops_writer'@'%'"),
 ('grant', 'G-100', "GRANT SELECT ON mall.ops_workflow_step TO 'ops_writer'@'%'");

-- 角色激活口径（03 §5.2-2 / §7-6）：三枚运行账号⛔ 默认激活任何角色 —— 登录即激活的角色能把"已撤销"的宽泛授权补回来
INSERT INTO `mall`.`ops_priv_ledger` (phase, tag, stmt) VALUES
 ('sql', 'S-01', "SET DEFAULT ROLE NONE TO 'ops_reader'@'%'"),
 ('sql', 'S-02', "SET DEFAULT ROLE NONE TO 'ops_writer'@'%'"),
 ('sql', 'S-03', "SET DEFAULT ROLE NONE TO 'ops_writer_admin'@'%'"),
 ('sql', 'S-04', "SET DEFAULT ROLE NONE TO 'ops_definer'@'%'"),
 ('sql', 'S-05', "ALTER USER 'ops_definer'@'%' ACCOUNT LOCK");

-- =====================================================================
-- §3 受控写入对象：**1 函数 + 7 过程**（03 §5.1 前言的对象计数唯一口径）
--   全部 `SQL SECURITY DEFINER`、定义者 = `ops_definer`@`%`；⛔ 第十枚对象、⛔ 第二枚函数
--   （辅助逻辑一律写进过程体/函数体内 —— 多一枚函数就把「摘要只有一个实现」这条破口重新打开）
--
--   🔴 为什么本节排在 §2 之后、§4 之前（三条实测硬事实，别再试错）：
--      `GRANT EXECUTE ON PROCEDURE mall.<尚不存在的例程>` ⇒ **ERROR 1305**，而 1305 ∉ 容错集 {1141,1147,1403}
--      ⇒ 若把建对象排在 §4 应用账本之后，G-70~G-84 会当场把整份脚本打断（exit 1、其后语句全不执行）；
--      反方向成立：`REVOKE EXECUTE ON PROCEDURE mall.<已存在的例程>`（没授过）⇒ 1403 ⇒ 跳过并记账；
--      表级 GRANT 指向不存在的表 ⇒ 1146（§0 已先把「表不存在」从容错集里摘出去）。
--
--   三条 DEFINER 纪律（03 §5 v1.9，七枚对象逐条适用；§5-④ 交定义级证据）：
--     ① 定义者是专用账户 `ops_definer`（口令只在建号那一次用到，S-05 随即 ACCOUNT LOCK，凭据不给任何应用）；
--     ② 体内不出现任何事务边界控制语句 ⇒ 全部写入与行锁由**调用方事务**承载（逐枚 × 事务边界的活证在 IT 档）；
--     ③ 锁保留至调用方提交/回滚 —— 所有 `SELECT ... FOR UPDATE` 与后续条件更新在同一事务内。
--   结果集口径：每枚过程只返回**一个**结果集，三态可分辨（成功 / 0 行 / 前置不成立）且带实际状态，
--     ⛔ 用 OUT 参数复制一套调用方读不到的状态、⛔ 用 SIGNAL 表达「正常但没做成」（那是 IT 侧判据的形状）。
--   幂等：`DROP ... IF EXISTS` + `CREATE`。⚠️ DROP 会连带 `mysql.procs_priv` 里已授的 EXECUTE 一起消失
--     ⇒ 例程授权只能由 §4 在建对象**之后**每次重授，⛔ 把手工补授当「已生效」。
--   🔴 写法硬约束（本批实测 4089 撞出来的）：例程定义存进 `mysql.routines` 时按 **utf8mb3** 存，
--     体内注释/COMMENT 里出现四字节字符（🔴🟡🟠 这类）⇒ `ERROR 4089 ... invalid utf8mb3 character string`，
--     创建当场失败。所以本节体内注释一律用【硬】/⛔/⚠️ 里的 **三字符合集**（⛔=U+26D4 三字节能用），
--     ⛔ 别把文件头那种 🔴 风格照抄进例程体。既有 §0/§0.2 不带 🔴 正是这个原因。
-- =====================================================================

-- 🔴 MO-M1f（实测驱动的新增，建任何例程之前）：把会话字符序钉成 ops 表那一枚。
--    现证三值：本机 `mall` 库 `default_collation_name` = **utf8mb4_unicode_ci**、ops 九表 collation 去重 =
--    **utf8mb4_unicode_ci**、而 `information_schema.routines` 里七枚例程建时的 `collation_connection` 去重 =
--    **utf8mb4_0900_ai_ci**（随建它的那个会话的默认，容器镜像与本机都可能不是表的那个）。
--    ⇒ 例程的字符串形参与局部变量带 `0900_ai_ci`，一旦与 `unicode_ci` 的列比较即
--    **ERROR 1267 Illegal mix of collations**。MO-M1e 第一枪撞到的就是这条：⛔ 判成「夹具病」——
--    真库里同样成立，只是**要调用才炸**，而 §5 的后置校验不调过程 ⇒ 上一批四道闸全绿也照样漏（假绿的成因）。
--    钉法取「建时字符序 = 表字符序」这一条（⛔ 把 ops 表改成 0900_ai_ci：那要动 03 §3 的 DDL 逐字来源，
--    且业务表本身是 utf8mb3_general_ci，同库三种字符序已经存在，动表等于把混用面再扩大）。
SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;

-- ---------------------------------------------------------------------
-- 3.1 函数 ops_compute_command_digest —— 命令摘要的唯一实现
--   编码规则 = 03 §5.1 v1.14 八条字节级规范；版本号 v2 既是函数内常量也在定义里可读（§5-④ 核对）
-- ---------------------------------------------------------------------
DROP FUNCTION IF EXISTS `mall`.`ops_compute_command_digest`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` FUNCTION `mall`.`ops_compute_command_digest`(p_plan_id BIGINT UNSIGNED, p_schema_version INT)
RETURNS CHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
LANGUAGE SQL
NOT DETERMINISTIC
READS SQL DATA
SQL SECURITY DEFINER
COMMENT '命令摘要唯一实现（digest_algo_version=v2，字节级编码规则见 03 §5.1 v1.14 八条 + 04 §F-42 的 schema_version 进摘要）：纯读、⛔ 无写副作用、形状/类型/标度超出当场拒；批准写摘要与执行前重算比对共用同一枚'
BEGIN
  /** 从计划行本身按 v1 规则编成唯一字节串再取 SHA2(串,256)；给 ops_approve_plan 批准时写摘要、给执行前核验重算比对，⛔ 不写任何列 */
  DECLARE v_algo_ver  VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT 'v2';   /* 【硬】 摘要规则版本号 = 规范化串串首前缀 `v<d>`；升版 ⇒ 旧已批准摘要一律判不匹配（03 §5.2-7），⛔ 静默兼容（v2 = v1 六段 + 第 7 段 schema_version，04 §F-42） */
  DECLARE v_action    VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci       DEFAULT NULL;
  DECLARE v_params    JSON              DEFAULT NULL;
  DECLARE v_precond   JSON              DEFAULT NULL;
  DECLARE v_incident  BIGINT UNSIGNED   DEFAULT NULL;
  DECLARE v_version   INT               DEFAULT NULL;
  DECLARE v_risk      TINYINT           DEFAULT NULL;
  DECLARE v_found     INT               DEFAULT 1;
  DECLARE v_json      JSON              DEFAULT NULL;
  DECLARE v_key       VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci      DEFAULT NULL;
  DECLARE v_path      VARCHAR(600) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci      DEFAULT NULL;
  DECLARE v_jt        VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci       DEFAULT NULL;
  DECLARE v_txt       MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT NULL;
  DECLARE v_val       MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT NULL;
  DECLARE v_label     VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT NULL;   /* 类型标签固定五枚：INT / DEC / STR / ENUM / JSONC（ABSENT 与 NULL 是三态标记） */
  DECLARE v_seg       MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT NULL;
  DECLARE v_enc       MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT '';
  DECLARE v_canon     MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci        DEFAULT NULL;
  DECLARE v_num       DECIMAL(20,4)     DEFAULT NULL;
  DECLARE v_doc_i     INT               DEFAULT 0;
  DECLARE v_i         INT               DEFAULT 0;
  DECLARE v_off       INT               DEFAULT 0;
  DECLARE v_base      INT               DEFAULT 0;
  DECLARE v_total     INT               DEFAULT 0;
  DECLARE v_rest      INT               DEFAULT 0;
  DECLARE v_ordinal   INT               DEFAULT 0;
  DECLARE v_is_crit   INT               DEFAULT 0;
  DECLARE v_fno       INT               DEFAULT 0;
  DECLARE v_exists    INT               DEFAULT 0;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  IF p_plan_id IS NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：入参 p_plan_id 为 NULL';
  END IF;
  IF p_schema_version IS NULL OR p_schema_version < 1 THEN
    /* 【硬】 04 §F-42 / 卡 M10：schema_version 进摘要 —— 缺失即 fail-loud（⛔ 不许默认 1 ⇒ 否则「改 Schema 旧审批仍可执行」不可检） */
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = 'digest：入参 p_schema_version 必须为 ≥1 的整数（= 动作 params_schema.schema_version）';
  END IF;

  SELECT `action`, `params`, `preconditions`, `incident_id`, `version`, `risk_level`
    INTO v_action, v_params, v_precond, v_incident, v_version, v_risk
    FROM mall.ops_repair_plan WHERE id = p_plan_id;

  IF v_found = 0 OR v_action IS NULL THEN
    /* 【硬】 计划行不存在必须 fail-loud：SHA2(NULL,256) 返回 NULL，而 ops_approve_plan 的前置是
       「approved_command_digest IS NULL」⇒ 返回 NULL 等于把一次性写的闸门永久开着（假绿形状） */
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = 'digest：计划行不存在（⛔ 不许返回 NULL——NULL 摘要会让审批前置「摘要 IS NULL」恒真）';
  END IF;

  /* 定长七字段（字段号固定，⛔ 裸串相接）：1 action / 2 incident_id / 3 version / 4 risk_level / 7 schema_version / 5 params / 6 preconditions
     （【硬】 第 7 段 = 04 §F-42 / 卡 M10：动作 `params_schema.schema_version` 进摘要 ⇒ 改 Schema 必使旧审批摘要不匹配）
     每段 `<字段号>:<类型标签>:<字节长度>:<值>`；目标订单、金额、币种在 5 的关键三键里（03 §5.1「覆盖 action+目标订单+params+金额币种+关键前置」） */
  SET v_canon = CONCAT(
        '1:STR:',  LENGTH(v_action), ':', v_action,
        '|2:INT:', LENGTH(CAST(v_incident AS CHAR)), ':', CAST(v_incident AS CHAR),
        '|3:INT:', LENGTH(CAST(v_version AS CHAR)), ':', CAST(v_version AS CHAR),
        '|4:INT:', LENGTH(CAST(v_risk AS CHAR)),    ':', CAST(v_risk AS CHAR),
        '|7:INT:', LENGTH(CAST(p_schema_version AS CHAR)), ':', CAST(p_schema_version AS CHAR));

  SET v_doc_i = 0;
  WHILE v_doc_i < 2 DO
    SET v_is_crit = IF(v_doc_i = 0, 1, 0);                 /* 只有 params 带关键三键固定位 */
    SET v_fno     = IF(v_doc_i = 0, 5, 6);
    SET v_json    = IF(v_doc_i = 0, v_params, v_precond);

    IF v_json IS NULL THEN
      SET v_canon = CONCAT(v_canon, '|', v_fno, ':NULL:0:');   /* 列本身为 NULL ⇒ 第三态 */
    ELSE
      IF JSON_TYPE(v_json) <> 'OBJECT' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：params/preconditions 顶层必须是 JSON 对象';
      END IF;
      IF JSON_LENGTH(v_json) > 128 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：对象键数超出 v1 编码上限 128';
      END IF;

      /* 【硬】 键序取法：JSON_KEYS + JSON_TABLE 按**字节**字典序逐位取（ORDER BY CAST(k AS BINARY)），
         ⛔ 让 MySQL JSON 列的默认键序决定摘要内容；
         ⛔ 也⛔ 用 GROUP_CONCAT 先把键表拼成串——group_concat_max_len 默认 1024，
            超了是**静默截断**并直接改变摘要（长度前缀再严谨也救不回被切掉的键） */
      SET v_enc = '';
      SELECT COUNT(*) INTO v_rest
        FROM JSON_TABLE(JSON_KEYS(v_json), '$[*]' COLUMNS (k VARCHAR(255) PATH '$')) jt
       WHERE jt.k NOT IN ('order_id', 'amount', 'currency');
      SET v_base  = IF(v_is_crit = 1, 3, 0);
      SET v_total = v_base + v_rest;
      SET v_i = 0;
      WHILE v_i < v_total DO
        SET v_ordinal = v_i + 1;
        IF v_is_crit = 1 AND v_i < 3 THEN
          SET v_key = ELT(v_i + 1, 'order_id', 'amount', 'currency');
        ELSE
          SET v_key = NULL;
          SET v_off = v_i - v_base;      /* 【硬】 LIMIT/OFFSET 只认例程变量的**裸标识**，写成 OFFSET (v_i - v_base) 报 1064（实测） */
          SELECT jt.k INTO v_key
            FROM JSON_TABLE(JSON_KEYS(v_json), '$[*]' COLUMNS (k VARCHAR(255) PATH '$')) jt
           WHERE jt.k NOT IN ('order_id', 'amount', 'currency')
           ORDER BY CAST(jt.k AS BINARY)
           LIMIT 1 OFFSET v_off;
          IF v_key IS NULL THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：键序取值失败（JSON_TABLE 行数与计数不一致）';
          END IF;
        END IF;
        SET v_path   = CONCAT('$."', REPLACE(REPLACE(v_key, '\\', '\\\\'), '"', '\\"'), '"');
        SET v_exists = IF(v_is_crit = 1, JSON_CONTAINS_PATH(v_json, 'one', v_path), 1);
        SET v_label = NULL; SET v_val = NULL;

        IF v_exists = 0 THEN
          SET v_label = 'ABSENT'; SET v_val = '';          /* ③ 三态之一：字段缺失 */
        ELSE
          SET v_jt = JSON_TYPE(JSON_EXTRACT(v_json, v_path));
          IF v_jt = 'NULL' THEN
            SET v_label = 'NULL'; SET v_val = '';          /* ③ 三态之二：显式 null */
          ELSEIF v_jt IN ('INTEGER', 'UNSIGNED INTEGER') THEN
            SET v_label = 'INT'; SET v_val = JSON_UNQUOTE(JSON_EXTRACT(v_json, v_path));
          ELSEIF v_jt IN ('DECIMAL', 'DOUBLE') THEN
            /* ④ 金额：先按 v1 标度归一（99.10 与 99.1 归一后同串），再编**无指数**十进制串 */
            SET v_txt = JSON_UNQUOTE(JSON_EXTRACT(v_json, v_path));
            IF v_txt NOT REGEXP '^-?[0-9]+([.][0-9]+)?([eE][-+]?[0-9]+)?$' THEN
              SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：金额不是合法十进制文本';
            END IF;
            SET v_num = CAST(v_txt AS DECIMAL(20,4));
            IF v_num = 0 AND v_txt REGEXP '[1-9]' THEN
              SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：金额非零却归一到 0.0000，超出 v1 标度（⛔ 静默压成 0 会造出碰撞）';
            END IF;
            SET v_label = 'DEC'; SET v_val = CAST(v_num AS CHAR);
          ELSEIF v_jt = 'STRING' THEN
            IF v_is_crit = 1 AND v_key = 'currency' THEN
              /* ④ 币种 ISO 4217 大写；⛔ 'cny' 与 'CNY' 编成两串 ⇒ 先归一再编码 */
              SET v_val = UPPER(TRIM(JSON_UNQUOTE(JSON_EXTRACT(v_json, v_path))));
              IF v_val NOT REGEXP '^[A-Z]{3}$' THEN
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：币种不是 ISO 4217 三字母码';
              END IF;
              SET v_label = 'ENUM';
            ELSE
              /* ② 类型标签固定 ⇒ 字符串 "1" 编成 STR、整数 1 编成 INT，⛔ 同一串 */
              SET v_label = 'STR'; SET v_val = JSON_UNQUOTE(JSON_EXTRACT(v_json, v_path));
            END IF;
          ELSEIF v_jt = 'BOOLEAN' THEN
            SET v_label = 'ENUM'; SET v_val = JSON_UNQUOTE(JSON_EXTRACT(v_json, v_path));
          ELSEIF v_jt IN ('OBJECT', 'ARRAY') THEN
            SIGNAL SQLSTATE '45000'
              SET MESSAGE_TEXT = 'digest：参数形状超出 v1 编码规则（嵌套深度 ≥ 2 层，⛔ 静默压平）';
          ELSE
            SIGNAL SQLSTATE '45000'
              SET MESSAGE_TEXT = 'digest：参数类型超出 v1 类型标签集（INT/DEC/STR/ENUM/JSONC）';
          END IF;
        END IF;

        SET v_seg = CONCAT(v_ordinal, ':NAME:', LENGTH(v_key), ':', v_key,
                           ';', v_ordinal, ':', v_label, ':', LENGTH(v_val), ':', v_val);
        SET v_enc = IF(v_enc = '', v_seg, CONCAT(v_enc, ';', v_seg));
        SET v_i = v_i + 1;
      END WHILE;

      SET v_canon = CONCAT(v_canon, '|', v_fno, ':JSONC:', LENGTH(v_enc), ':', v_enc);
    END IF;
    SET v_doc_i = v_doc_i + 1;
  END WHILE;

  /* ⑦ 串首版本前缀；⑥ 全程 UTF-8（列与连接都是 utf8mb4，LENGTH() 取的就是字节数） */
  SET v_canon = CONCAT(v_algo_ver, '|', v_canon);
  IF v_canon IS NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'digest：规范化串为 NULL（CONCAT 遇 NULL 传播）——⛔ 不得交给 SHA2';
  END IF;
  RETURN SHA2(v_canon, 256);
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- 3.2 过程 ops_lock_execution_auth —— 执行授权锁（v1.8；portal 只有 EXECUTE，⛔ 改不动任何列）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_lock_execution_auth`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_lock_execution_auth`(
  IN p_execution_id  BIGINT UNSIGNED,
  IN p_plan_id       BIGINT UNSIGNED,
  IN p_plan_version  INT,
  IN p_order_id      BIGINT UNSIGNED,
  IN p_expect_fence  INT UNSIGNED)
  SQL SECURITY DEFINER
  COMMENT '执行授权锁：锁执行行并逐条核对 plan_id/plan_version/order_id/action/fence，以结果集返回全部冻结执行依据；给 portal 在订单事务第一步调用，⛔ 不改任何列；行取不到 ⇒ NO_SUCH_EXECUTION 且 auth_ok=0（失败关闭，⛔ 空依据放行）'
BEGIN
  /** 锁执行行 + 核对冻结依据 + 返回快照：portal 的唯一执行依据来源（v1.9 ③ 锁持续到调用方事务结束） */
  DECLARE v_found    INT DEFAULT 1;
  DECLARE v_plan_id  BIGINT UNSIGNED;
  DECLARE v_version  INT;
  DECLARE v_order_id BIGINT UNSIGNED;
  DECLARE v_action   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_status   TINYINT;
  DECLARE v_fence    INT UNSIGNED;
  DECLARE v_digest   CHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_snap     JSON;
  DECLARE v_pre      JSON;
  DECLARE v_idem     VARCHAR(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_code     VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_reason   VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  -- D-M1e-3：SELECT ... INTO 取不到行时只发 NOT FOUND 告警，不加守卫则 v_found 恒 1、
  -- 下面那串 <> 全成 NULL ⇒ CONCAT_WS 回空串 ⇒ 被误判成「五项全中」而返回 AUTH_OK（静默成功）。
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `plan_id`, `plan_version`, `order_id`, `action`, `status`, `fence`,
         `params_digest`, `params_snapshot`, `preconditions_snapshot`, `idempotency_key`
    INTO v_plan_id, v_version, v_order_id, v_action, v_status, v_fence,
         v_digest, v_snap, v_pre, v_idem
    FROM mall.ops_repair_execution WHERE id = p_execution_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_EXECUTION';
    SET v_reason = CONCAT('execution_id=', p_execution_id);
  ELSE
    SET v_code = 'AUTH_MISMATCH';
    SET v_reason = CONCAT_WS(',',
        IF(v_plan_id  <> p_plan_id,      CONCAT('plan_id ', v_plan_id, '<>', p_plan_id),             NULL),
        IF(v_version  <> p_plan_version, CONCAT('version ', v_version, '<>', p_plan_version),         NULL),
        IF(v_order_id <> p_order_id,     CONCAT('order_id ', v_order_id, '<>', p_order_id),           NULL),
        IF(v_fence    <> p_expect_fence, CONCAT('fence ', v_fence, '<>', p_expect_fence),             NULL),
        IF(v_status   <> 1,              CONCAT('status=', v_status, ' 非 EXECUTING'),                NULL));
    IF v_reason IS NULL OR v_reason = '' THEN
      SET v_code = 'AUTH_OK'; SET v_reason = '五项全中且当前 EXECUTING';
    END IF;
  END IF;

  SELECT v_code AS auth_code, IF(v_code = 'AUTH_OK', 1, 0) AS auth_ok, v_reason AS reason,
         p_execution_id AS execution_id, v_plan_id AS frozen_plan_id, v_version AS frozen_plan_version,
         v_order_id AS frozen_order_id, v_action AS frozen_action, v_status AS actual_status,
         v_fence AS actual_fence, p_expect_fence AS expect_fence,
         v_digest AS params_digest, v_snap AS params_snapshot, v_pre AS preconditions_snapshot,
         v_idem AS idempotency_key;
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- 3.3 过程 ops_approve_plan —— 批准（四列一原子 + 资格位一次性消费）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_approve_plan`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_approve_plan`(
  IN p_plan_id           BIGINT UNSIGNED,
  IN p_expected_version  INT,
  IN p_approver          VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_schema_version    INT)
  SQL SECURITY DEFINER
  COMMENT '批准计划：锁行→断言 status=3 且版本匹配 且摘要为空 且资格位=1→调唯一摘要函数(带动作 schema_version)→四列一原子条件写并消费资格位；给 mall-admin(ops_writer_admin) 的 approve 端点'
BEGIN
  /** 批准唯一入口：同一条 UPDATE 原子写 status/approved_by/approved_at/approved_command_digest 并把 approval_eligible 归 0；结果集三态可分辨且带实际 status */
  DECLARE v_found    INT DEFAULT 1;
  DECLARE v_status   TINYINT;
  DECLARE v_version  INT;
  DECLARE v_elig     TINYINT;
  DECLARE v_digest   CHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_incident BIGINT UNSIGNED;
  DECLARE v_new      CHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_rc       INT DEFAULT 0;
  DECLARE v_code     VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE v_reason   VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  IF p_schema_version IS NULL OR p_schema_version < 1 THEN
    /* 【硬】 04 §F-42：批准时必须把动作 schema_version 一并进摘要；缺失 fail-loud（⛔ 不许默认 1） */
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = 'approve：入参 p_schema_version 必须为 ≥1 的整数（= 动作 params_schema.schema_version）';
  END IF;

  SELECT `status`, `version`, `approval_eligible`, `approved_command_digest`, `incident_id`
    INTO v_status, v_version, v_elig, v_digest, v_incident
    FROM mall.ops_repair_plan WHERE id = p_plan_id FOR UPDATE;

  SET v_code = 'PRECONDITION_FAILED'; SET v_reason = '';
  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_PLAN'; SET v_reason = CONCAT('plan_id=', p_plan_id);
    SET v_status = NULL; SET v_version = NULL; SET v_elig = NULL; SET v_digest = NULL;
  ELSEIF v_status = 4 AND v_digest IS NOT NULL THEN
    /* 重复 approve ⇒ 0 行 ⇒ 读实际状态返回原结果（03 §5.1 表末列；⛔ 审批不可重开） */
    SET v_code = 'ALREADY_APPROVED';
    SET v_reason = CONCAT('已是 APPROVED 且摘要已固化（approved_by=', IFNULL((SELECT `approved_by` FROM mall.ops_repair_plan WHERE id = p_plan_id), 'NULL'), ')');
  ELSEIF v_status <> 3 THEN
    SET v_code = 'NOT_AWAITING_APPROVAL';
    SET v_reason = CONCAT('实际 status=', v_status, '，批准只接受 3 AWAITING_APPROVAL');
  ELSEIF v_version <> p_expected_version THEN
    SET v_code = 'VERSION_MISMATCH';
    SET v_reason = CONCAT('If-Match 期望 version=', p_expected_version, ' 实际 ', v_version);
  ELSEIF v_elig <> 1 THEN
    /* 【硬】 资格位反例的可验收落点：高权把这行的 status 直接拨回 3（不动资格位/版本/摘要）后走正常审批 ⇒ 一律停在这里 */
    SET v_code = 'NOT_ELIGIBLE';
    SET v_reason = 'approval_eligible=0：审批资格未由 ops_plan_transition 的合法迁移发放（或已被消费/被驳回/已转 STALE 收回）';
  ELSEIF v_digest IS NOT NULL THEN
    SET v_code = 'DIGEST_PRESENT';
    SET v_reason = '待审态却已有摘要 ⇒ 该行被绕过过程改过，拒绝批准并交对账（03 §5.1 威胁模型 (b) 可检测+失败关闭）';
  ELSE
    SET v_new = mall.ops_compute_command_digest(p_plan_id, p_schema_version);   /* 【硬】 与执行前核验**同一枚**函数（同带动作 schema_version），⛔ 两套实现 */
    UPDATE mall.ops_repair_plan
       SET `status` = 4, `approved_by` = p_approver, `approved_at` = NOW(),
           `approved_command_digest` = v_new, `approval_eligible` = 0
     WHERE id = p_plan_id AND `status` = 3
       AND `approved_command_digest` IS NULL AND `approval_eligible` = 1;   /* 【硬】 NULL→值 单向条件写 + 资格一次性消费 */
    SET v_rc = ROW_COUNT();
    IF v_rc = 1 THEN
      INSERT INTO mall.ops_audit_event
            (incident_id, actor, action, before_state, after_state, detail, event_key)
      VALUES (v_incident, p_approver, 'APPROVE', '3', '4',
              JSON_OBJECT('plan_id', p_plan_id, 'version', v_version, 'approver', p_approver,
                          'digest', v_new, 'digest_rule', 'v2'),
              CONCAT('plan:', p_plan_id, ':APPROVE:', p_approver, ':v', v_version));
      SET v_code = 'APPROVED'; SET v_reason = '四列一原子写入完成，资格位已消费';
      SELECT `status`, `approval_eligible`, `approved_command_digest`
        INTO v_status, v_elig, v_digest
        FROM mall.ops_repair_plan WHERE id = p_plan_id;          /* 回读实际态再返回，⛔ 把入参当结果 */
    ELSE
      SET v_code = 'CONFLICT';
      SET v_reason = '条件更新 0 行：前置在锁内被并发改动（返回实际状态供调用方收敛，⛔ 客户端不许重试到成功）';
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_plan_id AS plan_id,
         v_status AS actual_status, v_version AS actual_version, v_elig AS approval_eligible,
         IF(v_digest IS NULL, 0, 1) AS digest_present, v_rc AS affected_rows,
         CASE v_status WHEN 1 THEN 'PLAN_READY' WHEN 2 THEN 'PRECHECKED' WHEN 3 THEN 'AWAITING_APPROVAL'
                       WHEN 4 THEN 'APPROVED' WHEN 5 THEN 'EXECUTING' WHEN 6 THEN 'VERIFYING'
                       WHEN 7 THEN 'RESOLVED' WHEN 8 THEN 'FAILED' WHEN 9 THEN 'ESCALATED'
                       WHEN 10 THEN 'STALE' WHEN 11 THEN 'REJECTED' ELSE NULL END AS status_name;
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- 3.4 过程 ops_plan_transition —— 计划状态机的唯一迁移入口（批准走 3.3，本过程⛔ 不许判 3→4）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_plan_transition`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_plan_transition`(
  IN p_plan_id     BIGINT UNSIGNED,
  IN p_from_status TINYINT,
  IN p_to_status   TINYINT,
  IN p_actor       VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_reason      VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '计划状态迁移（批准之外的一切迁移）：断言申报从态==实际态→按 03 §4.1 判「从态→到态」合法边→条件更新+同事务审计；资格位只在 2→3 发、驳回/转 STALE 收回；给 mall-admin(ops_writer_admin)'
BEGIN
  /** 表外转移一律拒：⛔ 只判「当前态=AWAITING_APPROVAL」不足以识别曾被驳回/失效后被高权拨回（识别依据是资格位+迁移记录） */
  DECLARE v_found      INT          DEFAULT 1;
  DECLARE v_status     TINYINT      DEFAULT NULL;
  DECLARE v_elig       TINYINT      DEFAULT NULL;
  DECLARE v_risk       TINYINT      DEFAULT NULL;
  DECLARE v_incident   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_elig_after TINYINT      DEFAULT NULL;
  DECLARE v_name       VARCHAR(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_rc         INT          DEFAULT 0;
  DECLARE v_code       VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_reason     VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status`, `approval_eligible`, `incident_id`, `risk_level`
    INTO v_status, v_elig, v_incident, v_risk
    FROM mall.ops_repair_plan WHERE id = p_plan_id FOR UPDATE;      /* 锁保留至调用方事务结束 */

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_PLAN'; SET v_reason = CONCAT('plan_id=', p_plan_id);
  ELSEIF p_actor IS NULL OR p_actor = '' THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'p_actor 必填（可信身份，⛔ 采信请求体自报）';
  ELSEIF v_status <> p_from_status THEN
    SET v_code = 'FROM_MISMATCH';
    SET v_reason = CONCAT('申报从态=', p_from_status, ' 实际=', v_status);
  ELSEIF NOT (   (p_from_status = 1 AND p_to_status = 2)
              OR (p_from_status = 2 AND p_to_status = 3)
              OR (p_from_status = 3 AND p_to_status = 11)
              OR (p_from_status = 4 AND p_to_status = 5)
              OR (p_from_status = 2 AND p_to_status = 5 AND v_risk = 1)
              OR (p_from_status = 5 AND p_to_status = 6)
              OR (p_from_status = 6 AND p_to_status IN (7, 8, 9))
              OR (p_from_status IN (1, 2, 3, 4, 5, 6) AND p_to_status = 10)) THEN
    /* 合法边集逐条来自 03 §4.1。刻意留在表外的非法族（评审点名的四条）：
       4→3 审批不可重开 ｜ 11→3 与 10→3 驳回/失效后重新进入审批 ｜ 11→4 与 10→4 复用旧批准
       ｜ 3→4 批准只能走 ops_approve_plan（四列一原子 + 摘要 + 资格消费）
       ＋ 【硬】 新增（卡 M10 启用段 · L1 免审批档，2026-10-16 用户令「按甲做」）：`2→5` = PRECHECKED 直进 EXECUTING，
          ⛔ **只对 `risk_level = 1` 开放**（数据库侧硬守卫，⛔ 不靠应用层自觉）；需审批档（L2/L3）仍必经 APPROVED(4)。
          ⚠️ 该边的应用侧孪生守卫 = 网关 `ActionRegistry.approvalRequired(action)==false`（两道口径互相独立）。
       ⚠️ 5→8 与 5→9 也留表外：§4.1 只把 RESOLVED/FAILED/ESCALATED 的来态写成「execution 已终态」⇒ 从 VERIFYING 出发，
          计划不经 VERIFYING 直接判失败没有口径来源 ⇒ 本批不擅自补边（回执里记一条待拍板） */
    SET v_code = 'ILLEGAL_EDGE';
    SET v_reason = CONCAT('边 ', p_from_status, '>', p_to_status, ' 不在 §4.1 表内');
  ELSE
    SET v_name = CASE
        WHEN p_to_status = 2  THEN 'PRECHECK'        WHEN p_to_status = 3  THEN 'SUBMIT_APPROVAL'
        WHEN p_to_status = 5  THEN 'EXECUTE'         WHEN p_to_status = 6  THEN 'VERIFY'
        WHEN p_to_status = 7  THEN 'RESOLVE'         WHEN p_to_status = 8  THEN 'FAIL'
        WHEN p_to_status = 9  THEN 'ESCALATE'        WHEN p_to_status = 10 THEN 'STALE'
        ELSE 'REJECT' END;
    SET v_elig_after = CASE
        WHEN p_from_status = 2 AND p_to_status = 3 THEN 1     /* 发资格位：唯一一处 */
        WHEN p_to_status IN (10, 11)               THEN 0     /* 收回：驳回 / 转 STALE */
        ELSE v_elig END;
    UPDATE mall.ops_repair_plan
       SET `status` = p_to_status, `approval_eligible` = v_elig_after
     WHERE id = p_plan_id AND `status` = p_from_status;       /* 申报从态进 WHERE ⇒ 并发下后到者 0 行 */
    SET v_rc = ROW_COUNT();
    IF v_rc = 0 THEN
      SET v_code = 'CONFLICT';
      SET v_reason = '条件更新 0 行（读实际状态收敛，⛔ 重试到成功）';
    ELSE
      INSERT INTO mall.ops_audit_event
            (incident_id, actor, `action`, before_state, after_state, detail, event_key)
      VALUES (v_incident, p_actor, v_name, CAST(p_from_status AS CHAR), CAST(p_to_status AS CHAR),
              JSON_OBJECT('plan_id', p_plan_id, 'reason', p_reason, 'approval_eligible_after', v_elig_after),
              CONCAT('plan:', p_plan_id, ':', v_name, ':', p_actor, ':', p_from_status, '>', p_to_status));
      SET v_code = 'TRANSITIONED'; SET v_reason = '迁移与审计同事务完成';
      SET v_status = p_to_status; SET v_elig = v_elig_after;
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_plan_id AS plan_id,
         v_status AS actual_status, v_elig AS approval_eligible,
         p_from_status AS declared_from, p_to_status AS requested_to, v_rc AS affected_rows,
         CASE v_status WHEN 1 THEN 'PLAN_READY' WHEN 2 THEN 'PRECHECKED' WHEN 3 THEN 'AWAITING_APPROVAL'
                       WHEN 4 THEN 'APPROVED' WHEN 5 THEN 'EXECUTING' WHEN 6 THEN 'VERIFYING'
                       WHEN 7 THEN 'RESOLVED' WHEN 8 THEN 'FAILED' WHEN 9 THEN 'ESCALATED'
                       WHEN 10 THEN 'STALE' WHEN 11 THEN 'REJECTED' ELSE NULL END AS status_name;
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- 3.5 过程 ops_event_append —— 普通事件的序号分配唯一入口（撤了 last_event_seq 的 UPDATE 之后留的合法出口）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_event_append`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_event_append`(
  IN p_run_id     BIGINT UNSIGNED,
  IN p_owner      VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_fence      INT UNSIGNED,
  IN p_event_type VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_agent_id   VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_task_id    VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_payload    JSON)
  SQL SECURITY DEFINER
  COMMENT '普通事件追加唯一入口：锁 run 行→所有权三件套(worker_owner + lease_until>NOW() + fence)成立才把 last_event_seq+1 并与事件行同事务提交；给 mall-ai worker(p_owner 取自进程身份 mall.ops.worker-id)；失权旧 worker 得「未持有租约」且 0 行插入'
BEGIN
  /** 序号 + 事件同事务（⛔ 出现「事件插了、水位没动」的半提交）；⛔ 本过程不写任何账务列 */
  DECLARE v_found    INT          DEFAULT 1;
  DECLARE v_owner    VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_lease    DATETIME     DEFAULT NULL;
  DECLARE v_fence    INT UNSIGNED DEFAULT NULL;
  DECLARE v_seq      BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_status   TINYINT      DEFAULT NULL;
  DECLARE v_new_seq  BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_rc       INT          DEFAULT 0;
  DECLARE v_code     VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_reason   VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `worker_owner`, `lease_until`, `fence`, `last_event_seq`, `status`
    INTO v_owner, v_lease, v_fence, v_seq, v_status
    FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
  ELSEIF p_payload IS NULL THEN
    SET v_code = 'PRECONDITION_FAILED';
    SET v_reason = 'p_payload 为 NULL（ops_diagnosis_event.payload NOT NULL，⛔ 让 1048 打断调用方事务）';
  ELSEIF NOT (v_owner <=> p_owner AND v_lease > NOW() AND v_fence <=> p_fence) THEN
    /* 三件套缺一不可：⛔ 只比 fence 等于承认「知道 fence 数的人就是持有租约的人」（v1.16①） */
    SET v_code = 'LEASE_NOT_HELD';
    SET v_reason = CONCAT('持有者=', IFNULL(v_owner, 'NULL'),
                          ' 租约=', IFNULL(CAST(v_lease AS CHAR), 'NULL'),
                          ' fence=', IFNULL(v_fence, 'NULL'),
                          ' 申报者=', IFNULL(p_owner, 'NULL'),
                          ' 申报fence=', IFNULL(p_fence, 'NULL'));
  ELSE
    SET v_new_seq = v_seq + 1;
    UPDATE mall.ops_diagnosis_run SET `last_event_seq` = v_new_seq
     WHERE id = p_run_id AND `worker_owner` = p_owner AND `lease_until` > NOW() AND `fence` = p_fence;
    SET v_rc = ROW_COUNT();
    IF v_rc = 0 THEN
      SET v_code = 'LEASE_NOT_HELD'; SET v_new_seq = NULL;
      SET v_reason = '条件更新 0 行（所有权在语句级窗口内失效）';
    ELSE
      INSERT INTO mall.ops_diagnosis_event
            (run_id, seq, event_type, agent_id, task_id, payload)
      VALUES (p_run_id, v_new_seq, p_event_type, p_agent_id, p_task_id, p_payload);
      /* ⛔ 列清单里没有 event_class 与四个账务列 ⇒ 恒取 DDL 默认 class=1，普通账号造不出账务事件 */
      SET v_code = 'APPENDED'; SET v_reason = '序号与事件同事务落库（SSE 可先落库再推流）';
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id,
         v_new_seq AS new_seq, v_seq AS previous_seq, v_rc AS affected_rows,
         v_status AS actual_status, v_owner AS actual_owner, v_fence AS actual_fence,
         v_lease AS actual_lease_until;
END$$
DELIMITER ;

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

-- ---------------------------------------------------------------------
-- 3.7 过程 ops_budget_apply —— 预算四列 + 账务事件的唯一入口（五路；§5.1.1 迁移矩阵逐格落码）
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_budget_apply`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_budget_apply`(
  IN p_run_id               BIGINT UNSIGNED,
  IN p_fence                INT UNSIGNED,
  IN p_op                   TINYINT,
  IN p_reservation_id       VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_amount               DECIMAL(10,4),
  IN p_price_table_version  VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  IN p_fx_rate_version      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '预算唯一入口（1 预留 / 2 结算 / 3 释放 / 4 待核账 / 5 改上限）：budget_event_kind 由 op 映射、⛔ 调用者填；预留走上限守卫，结算超额也照实入账并同事务置持久停止位，op=5 是 budget_limit 唯一写入口且受四道门约束；给 mall-ai(ops_writer)'
BEGIN
  /** 五路合一：run 的预算四列与 last_event_seq 都不在任何运行账号的 INSERT/UPDATE 清单内 ⇒ 除本过程无第二条写路径（§5.1.1 矩阵逐格对应下面的断言） */
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_fence     INT UNSIGNED DEFAULT NULL;
  DECLARE v_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_lease     DATETIME     DEFAULT NULL;
  DECLARE v_seq       BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_limit     DECIMAL(10,4) DEFAULT NULL;
  DECLARE v_currency  CHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci      DEFAULT NULL;
  DECLARE v_reserved  DECIMAL(10,4) DEFAULT NULL;
  DECLARE v_settled   DECIMAL(10,4) DEFAULT NULL;
  DECLARE v_overrun   TINYINT      DEFAULT NULL;
  DECLARE v_new_seq   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_kind      TINYINT      DEFAULT NULL;   /* 由 op 映射：1→1 2→2 3→3 4→4；op=5 非账务（NULL） */
  DECLARE v_event_type VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE v_res_here  INT          DEFAULT 0;   /* 本 run 内该预留号的 kind=1 轨迹 */
  DECLARE v_set_here  INT          DEFAULT 0;
  DECLARE v_rel_here  INT          DEFAULT 0;
  DECLARE v_pend_here INT          DEFAULT 0;
  DECLARE v_elsewhere INT          DEFAULT 0;   /* 别的 run 占用同一预留号（矩阵不变量①） */
  DECLARE v_orig_amt  DECIMAL(10,4) DEFAULT NULL;
  DECLARE v_biz_cnt   INT          DEFAULT 0;   /* 该 run 已发生过的账务事件数（op=5 阶段门） */
  DECLARE v_cfg_once  INT          DEFAULT 0;   /* 该 run 是否已配置过上限（op=5 一次性门的可判别证据） */
  DECLARE v_derived   DECIMAL(10,4) DEFAULT NULL;
  DECLARE v_trusted   DECIMAL(10,4) DEFAULT 2.0000;   /* 【硬】服务端可信配置常数 mall.ops.budget.max-limit（v1 = 2.0000 CNY） */
  DECLARE v_set_ev    DECIMAL(10,4) DEFAULT NULL;
  DECLARE v_over_now  TINYINT      DEFAULT 0;
  DECLARE v_rc        INT          DEFAULT 0;
  DECLARE v_ev_rc     INT          DEFAULT 0;
  DECLARE v_aud_rc    INT          DEFAULT 0;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status`, `fence`, `worker_owner`, `lease_until`, `last_event_seq`,
         `budget_limit`, `budget_currency`, `budget_reserved`, `budget_settled`, `budget_overrun`
    INTO v_status, v_fence, v_owner, v_lease, v_seq,
         v_limit, v_currency, v_reserved, v_settled, v_overrun
    FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
  ELSEIF p_op NOT BETWEEN 1 AND 5 THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = CONCAT('p_op=', IFNULL(p_op, 'NULL'), ' 只允许 1..5');
  ELSEIF p_op BETWEEN 1 AND 4 AND (p_price_table_version IS NULL OR p_price_table_version = ''
                                   OR p_fx_rate_version IS NULL OR p_fx_rate_version = '') THEN
    /* 矩阵不变量③：一笔账务必须能与 price_table_version / fx_rate_version 逐项对上 ⇒ 缺版本先拒，
       ⛔ 让 ops_diagnosis_event 的 CHECK 抛 3819 把调用方事务打断（那已经是失败之后的形状，不是守卫） */
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = '账务四列（价格表版本/换算率版本）必填';
  ELSEIF p_op BETWEEN 1 AND 4 AND (p_reservation_id IS NULL OR p_reservation_id = '') THEN
    SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'op=1..4 的预留号必填（class=2 的 CHECK 要求同非空）';
  ELSEIF p_op BETWEEN 1 AND 4 AND NOT (v_fence <=> p_fence) THEN
    SET v_code = 'STALE_FENCE'; SET v_reason = CONCAT('fence 不符：持有=', IFNULL(v_fence,'NULL'), ' 申报=', IFNULL(p_fence,'NULL'));
  ELSE
    /* 【硬】 budget_event_kind 由 op 映射（03 §5.1 v1.15），⛔ 五路里任何一路都不接受调用者自报 kind */
    SET v_kind = CASE p_op WHEN 1 THEN 1 WHEN 2 THEN 2 WHEN 3 THEN 3 WHEN 4 THEN 4 ELSE NULL END;
    SET v_event_type = CASE p_op WHEN 1 THEN 'budget_reserved' WHEN 2 THEN 'budget_settled'
                                 WHEN 3 THEN 'budget_released' WHEN 4 THEN 'budget_reconciling' END;

    IF p_op BETWEEN 1 AND 4 THEN
      /* 矩阵不变量①：预留与结算/释放只能引用**本 run 内真实存在**的预留 ⇒ 本 run 与「别的 run」两处分位数 */
      SELECT COALESCE(SUM(budget_event_kind = 1 AND run_id =  p_run_id), 0),
             COALESCE(SUM(budget_event_kind = 2 AND run_id =  p_run_id), 0),
             COALESCE(SUM(budget_event_kind = 3 AND run_id =  p_run_id), 0),
             COALESCE(SUM(budget_event_kind = 4 AND run_id =  p_run_id), 0),
             COALESCE(SUM(run_id <> p_run_id), 0)
        INTO v_res_here, v_set_here, v_rel_here, v_pend_here, v_elsewhere
        FROM mall.ops_diagnosis_event WHERE reservation_id = p_reservation_id;

      IF v_elsewhere > 0 THEN
        SET v_code = 'CROSS_RUN_RESERVATION';
        SET v_reason = CONCAT('预留号 ', p_reservation_id, ' 已被别的 run 占用（reservation_id 全局唯一：run_id + 单调序号拼）');
      ELSEIF p_op = 1 AND p_amount IS NULL THEN
        SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'op=1 预留必须给金额（= CEILING(保守上界×10⁴)/10⁴，⛔ 平均成本）';
      ELSEIF p_op = 1 AND v_res_here > 0 THEN
        SET v_code = 'DUPLICATE_RESERVATION';
        SET v_reason = '同预留号 + kind=1 已存在 ⇒ 发请求前被拒（数据库侧还有 uk_ops_diag_event_budget 兜底，⛔ 出现「扣了钱没留痕」）';
      ELSEIF p_op = 2 AND v_res_here = 0 THEN
        SET v_code = 'NO_RESERVATION'; SET v_reason = '矩阵行 2 前态不成立：本 run 内该预留号没有 kind=1';
      ELSEIF p_op = 2 AND v_set_here > 0 THEN
        SET v_code = 'ALREADY_SETTLED';
        SET v_reason = '同预留二次结算 ⇒ 拒且聚合值逐字节不变（矩阵行 2「重复调用」）';
      ELSEIF p_op = 2 AND v_rel_here > 0 THEN
        SET v_code = 'RELEASED_NOT_SETTLEABLE';
        SET v_reason = '释放后再结算 ⇒ 拒（矩阵不变量②：同一预留⛔ 经不同 op 组合把 budget_reserved 减两次）';
      ELSEIF p_op = 3 AND v_res_here = 0 THEN
        SET v_code = 'NO_RESERVATION'; SET v_reason = '矩阵行 3 前态不成立：没有 kind=1 就无从释放';
      ELSEIF p_op = 3 AND v_set_here > 0 THEN
        SET v_code = 'SETTLED_NOT_RELEASABLE'; SET v_reason = '先结算再释放 ⇒ 拒（矩阵不变量②：同一预留⛔ 经不同 op 组合把 budget_reserved 减两次）';
      ELSEIF p_op = 3 AND v_rel_here > 0 THEN
        SET v_code = 'ALREADY_RELEASED';
        SET v_reason = '重复释放 ⇒ 断言不成立（⛔ 只靠唯一键——第一次释放后再释放是不同键，唯一键挡不住）';
      ELSEIF p_op = 4 AND v_set_here = 0 THEN
        SET v_code = 'NO_SETTLEMENT_YET'; SET v_reason = '必须先有 kind=2 的结算事实才允许标待核账（⛔ 用 pending 顶替 settle 落账）';
      ELSEIF p_op = 4 AND v_pend_here > 0 THEN
        SET v_code = 'ALREADY_PENDING'; SET v_reason = '每预留一次性标记（后续核账写 payload + 审计，⛔ 再插同 kind）';
      ELSEIF p_op = 1 AND v_overrun <> 0 THEN
        /* 持久停止位：此后所有 op=1 都因这个条件不成立而被拒（⛔ 只发日志指望 worker 自觉） */
        SET v_code = 'BUDGET_STOPPED'; SET v_reason = CONCAT('budget_overrun=', v_overrun, ' ⇒ 预留一律拒');
      ELSEIF p_op = 1 AND v_settled + v_reserved + p_amount > v_limit THEN
        SET v_code = 'OVER_BUDGET_LIMIT';
        SET v_reason = CONCAT('上限守卫不成立：', v_settled, '+', v_reserved, '+', p_amount, ' > ', v_limit);
      ELSEIF p_op = 2 AND p_amount IS NULL THEN
        SET v_code = 'PRECONDITION_FAILED'; SET v_reason = 'op=2 结算必须给实际账单金额';
      ELSE
        /* 原预留额：kind=1 事件 payload 里的 $.amount（写入时按字符串存 ⇒ ⛔ JSON 数字往返造成十进制漂移） */
        IF p_op IN (2, 3) THEN
          SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.amount')) AS DECIMAL(10,4))
            INTO v_orig_amt
            FROM mall.ops_diagnosis_event
           WHERE reservation_id = p_reservation_id AND budget_event_kind = 1 AND run_id = p_run_id
           LIMIT 1;
          IF v_orig_amt IS NULL THEN
            SIGNAL SQLSTATE '45000'
              SET MESSAGE_TEXT = 'budget_apply：kind=1 轨迹在但 payload.amount 取不到 ⇒ 账务轨迹被破坏，失败关闭（⛔ 按 0 结算）';
          END IF;
        END IF;

        IF p_op IN (2, 3) AND v_reserved < v_orig_amt THEN
          SET v_code = 'RESERVE_UNDERFLOW';
          SET v_reason = CONCAT('budget_reserved=', v_reserved, ' < 原预留额 ', v_orig_amt, '（矩阵行 2/3 前态守卫）');
        ELSE
          SET v_new_seq = v_seq + 1;
          /* 序号水位与账务事件同事务：卡 ㉥「序号双入口自洽」——普通事件与账务事件都走 last_event_seq+1 */
          IF p_op = 1 THEN
            UPDATE mall.ops_diagnosis_run
               SET `budget_reserved` = `budget_reserved` + p_amount, `last_event_seq` = v_new_seq
             WHERE id = p_run_id AND `fence` = p_fence AND `budget_overrun` = 0
               AND `budget_settled` + `budget_reserved` + p_amount <= `budget_limit`;
          ELSEIF p_op = 2 THEN
            /* 【硬】 超额也照实入账（远端成本已发生，回滚本地事务 = 漏记真实费用）：
               WHERE ⛔ 不含 settled<=limit 守卫；超预留或超上限 ⇒ 同事务置持久停止位 budget_overrun=1 */
            SET v_set_ev = IF(p_amount > v_orig_amt OR v_settled + p_amount > v_limit, 1, 0);
            UPDATE mall.ops_diagnosis_run
               SET `budget_reserved` = `budget_reserved` - v_orig_amt,
                   `budget_settled`  = `budget_settled` + p_amount,
                   `budget_overrun`  = IF(v_set_ev = 1, 1, `budget_overrun`),
                   `last_event_seq`  = v_new_seq
             WHERE id = p_run_id AND `fence` = p_fence AND `budget_reserved` >= v_orig_amt;
          ELSEIF p_op = 3 THEN
            UPDATE mall.ops_diagnosis_run
               SET `budget_reserved` = `budget_reserved` - v_orig_amt, `last_event_seq` = v_new_seq
             WHERE id = p_run_id AND `fence` = p_fence AND `budget_reserved` >= v_orig_amt;
          ELSE
            UPDATE mall.ops_diagnosis_run
               SET `last_event_seq` = v_new_seq
             WHERE id = p_run_id AND `fence` = p_fence;
          END IF;
          SET v_rc = ROW_COUNT();

          IF v_rc = 0 THEN
            SET v_code = 'GUARD_REJECTED';
            SET v_reason = '条件更新 0 行：fence/停止位/上限/预留额度其中之一在锁内不成立（聚合值与事件都不留痕）';
            SET v_new_seq = NULL;
          ELSE
            INSERT INTO mall.ops_diagnosis_event
                  (run_id, seq, event_type, agent_id, task_id, payload,
                   event_class, reservation_id, budget_event_kind, price_table_version, fx_rate_version)
            VALUES (p_run_id, v_new_seq, v_event_type, NULL, NULL,
                    JSON_OBJECT('reservation_id', p_reservation_id, 'op', p_op,
                                'amount', IFNULL(CAST(p_amount AS CHAR), ''),
                                'orig_reserved', IFNULL(CAST(v_orig_amt AS CHAR), ''),
                                'price_table_version', p_price_table_version,
                                'fx_rate_version', p_fx_rate_version,
                                'budget_currency', v_currency),
                    2, p_reservation_id, v_kind, p_price_table_version, p_fx_rate_version);
            SET v_ev_rc = ROW_COUNT();
            SET v_reserved = IF(p_op = 1, v_reserved + p_amount,
                                IF(p_op = 2, v_reserved - v_orig_amt,
                                   IF(p_op = 3, v_reserved - v_orig_amt, v_reserved)));
            SET v_settled  = IF(p_op = 2, v_settled + p_amount, v_settled);
            IF p_op = 2 AND v_set_ev = 1 THEN
              SET v_over_now = 1;
              INSERT INTO mall.ops_audit_event
                    (incident_id, actor, `action`, before_state, after_state, detail, event_key)
              VALUES (NULL, 'svc:budget-gate', 'ESCALATE', CAST(v_overrun AS CHAR), '1',
                      JSON_OBJECT('run_id', p_run_id, 'reservation_id', p_reservation_id,
                                  'settled', v_settled, 'budget_limit', v_limit,
                                  'reason', '结算超预留或累计超上限 ⇒ 持久停止位已置 1，此后所有预留被拒'),
                      CONCAT('run:', p_run_id, ':BUDGET_STOP'));
              SET v_aud_rc = ROW_COUNT();
              SET v_overrun = 1;
            END IF;
            SET v_code = CASE p_op WHEN 1 THEN 'RESERVED' WHEN 2 THEN 'SETTLED'
                                   WHEN 3 THEN 'RELEASED' WHEN 4 THEN 'PENDING' END;
            SET v_reason = CONCAT(v_code, ' 账务事件 kind=', v_kind, ' seq=', v_new_seq, ' 与聚合值同事务提交',
                                  IF(v_set_ev = 1, '；本轮已触发停止位', ''));
          END IF;
        END IF;
      END IF;
    ELSE
      /* ---------- op=5 configure：budget_limit 的唯一写入口，四道门逐条落码（03 §5.1 v1.16②） ---------- */
      /* 来源门（v1 落法）：限额 = 过程体内「已批准价格表版本 → 限额」的派生值，⛔ 取自请求体 p_amount、⛔ 取自模型输出。
         v1 只有一档批准配置（服务端可信常数 mall.ops.budget.max-limit = 2.0000 CNY，决策 8.39 已拍「run 级总限额」口径）
         ⇒ 任何已批准版本派生出同一个值；版本取不到（NULL/空串）⇒ 派生不出 ⇒ SOURCE_GATE_REFUSED
           （与 03 §3.3「取不到价格配置 ⇒ 拒绝发起调用并记录拒因」同一条纪律，⛔ 靠 DDL 默认值绕过钱闸）。
         ⚠️ 「版本 → 限额」在 v1 是过程体内的一档常数（⛔ 无价格表，九表口径不动）⇒ 卡 ⑪ 的「删掉派生逻辑必红」
            就红在这三行：删掉后 v_derived 恒 NULL ⇒ 连合法配置都写不进去。 */
      SET v_derived = IF(p_price_table_version IS NULL OR p_price_table_version = '', NULL, v_trusted);

      SELECT COALESCE(SUM(event_class = 2), 0)
        INTO v_biz_cnt
        FROM mall.ops_diagnosis_event WHERE run_id = p_run_id;
      IF v_status <> 1 OR v_fence <> 0 OR v_owner IS NOT NULL OR v_lease IS NOT NULL THEN
        SET v_code = 'PHASE_GATE_REFUSED';
        SET v_reason = CONCAT('阶段门：status=', v_status, ' fence=', v_fence,
                              ' owner=', IFNULL(v_owner, 'NULL'), ' 已领取或已开始 ⇒ 本路永久关闭');
      ELSEIF v_reserved <> 0 OR v_settled <> 0 OR v_overrun <> 0 OR v_biz_cnt > 0 THEN
        SET v_code = 'PHASE_GATE_REFUSED';
        SET v_reason = CONCAT('阶段门：已有账务活动 reserved=', v_reserved, ' settled=', v_settled,
                              ' overrun=', v_overrun, ' 账务事件数=', v_biz_cnt);
      ELSEIF p_price_table_version IS NULL OR p_price_table_version = '' THEN
        SET v_code = 'SOURCE_GATE_REFUSED';
        SET v_reason = '来源门：限额必须由服务端价格配置版本派生（取不到价格表 ⇒ 拒发起，⛔ 靠默认值绕过钱闸）';
      ELSEIF p_amount IS NOT NULL AND p_amount > v_trusted THEN
        /* 【硬】 值域门：参数大于可信常数 ⇒ 当场拒（⛔ 接受「调用方自报一个更大的数」） */
        SET v_code = 'VALUE_GATE_REFUSED';
        SET v_reason = CONCAT('请求的上限 ', p_amount, ' 超过服务端可信配置常数 mall.ops.budget.max-limit = ', v_trusted);
      ELSEIF p_amount IS NOT NULL AND NOT (p_amount <=> v_derived) THEN
        SET v_code = 'SOURCE_GATE_REFUSED';
        SET v_reason = CONCAT('来源门：该价格表版本派生值是 ', v_derived, ' ⇒ 要更高限额只能改配置 + 走配置变更审计后重建 run');
      ELSE
        SELECT COUNT(*) INTO v_cfg_once FROM mall.ops_audit_event
         WHERE event_key = CONCAT('run:', p_run_id, ':BUDGET_CONFIGURE');
        IF v_cfg_once > 0 THEN
          /* 一次性门：本 run 已配置过一次 ⇒ ⛔ 静默改写，只回读实际值（幂等） */
          SET v_code = 'ALREADY_CONFIGURED';
          SET v_reason = '一次性门：同 run 第二次配置 ⇒ 0 行写、返回实际值';
        ELSE
          UPDATE mall.ops_diagnosis_run
             SET `budget_limit` = v_derived, `budget_currency` = 'CNY'
           WHERE id = p_run_id AND `status` = 1 AND `fence` = 0
             AND `budget_limit` = v_trusted AND `budget_currency` = 'CNY';   /* 条件写 + 同币种断言 */
          SET v_rc = ROW_COUNT();
          INSERT INTO mall.ops_audit_event
                (incident_id, actor, `action`, before_state, after_state, detail, event_key)
          VALUES (NULL, 'svc:budget-gate', 'NOTE', CAST(v_limit AS CHAR), CAST(v_derived AS CHAR),
                  JSON_OBJECT('run_id', p_run_id, 'price_table_version', p_price_table_version,
                              'requested_amount', p_amount, 'derived_limit', v_derived,
                              'trusted_max_limit', v_trusted, 'rows_written', v_rc),
                  CONCAT('run:', p_run_id, ':BUDGET_CONFIGURE'));
          SET v_aud_rc = ROW_COUNT();
          SET v_limit = v_derived;
          SET v_code = 'LIMIT_CONFIGURED';
          SET v_reason = CONCAT('四道门全过；派生值与 DDL 默认同为 ', v_trusted,
                                ' 时 v_rc=0 属预期（MySQL 只数「值真的变了」的行）⇒ 一次性门另由审计 BUDGET_CONFIGURE 判定');
        END IF;
      END IF;
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id, p_op AS op,
         v_kind AS budget_event_kind, p_reservation_id AS reservation_id,
         v_limit AS budget_limit, v_currency AS budget_currency,
         v_reserved AS budget_reserved, v_settled AS budget_settled, v_overrun AS budget_overrun,
         v_new_seq AS event_seq, v_rc AS rows_written, v_ev_rc AS event_rows, v_aud_rc AS audit_rows,
         v_status AS actual_status, v_fence AS actual_fence;
END$$
DELIMITER ;

-- ---------------------------------------------------------------------
-- 3.8 过程 ops_request_cancel —— 活动态取消请求的唯一入口（🔴 MO-D104-5，决策 D104 第 5 条 (甲)）
--   为什么必须有这枚过程：admin 侧对 `ops_diagnosis_run.status` ⛔ 无列级 UPDATE（G-24/G-44/G-85 三张清单里
--   都没有 status），而 `ops_run_lifecycle(op=4)` 的收口要「所有权三件套」（worker_owner + 有效租约 + 申报
--   fence）—— 请求取消的是**人**、持租约的是 **worker**，两者不是同一身份 ⇒ admin 无任何合法通道把取消位递过去。
--   MO-M5e2 因此把 `/cancel` 如实收窄成 503（⛔ 不回假 202）；本过程就是那条补上的合法通道。
--   三条口径（⛔ 与 worker 那半套并存，本过程不自造第二套取消位）：
--     ① `2 RUNNING` ⇒ 只把取消位递到 `6 CANCELLING`；终态仍由持租约的 worker 在节点边界观测后走 op=4 的 6→7
--        （`jobs/ops_diagnose.py` 的 `except RunCancelled` 那一支 + `OpsRoutineBehaviorIT` 已实测的 6→7 合法边）。
--     ② `1 QUEUED` 且 `worker_owner/lease_until` 双空（从未被领取）⇒ **同事务直接收敛到 7 CANCELLED**：
--        没有租约持有者就没有能应答的人，`op=3 夺权`对「租约从未生效」的行一律 TAKEOVER_REFUSED ⇒ 只写 6 会留下
--        **谁也收不了口的 CANCELLING 死档**（现证：`ops_run_lifecycle` 的 op=3 第一道门就是 `v_lease IS NULL`）。
--     ③ 终态 3/4/5/7 ⇒ `REFUSED_TERMINAL` 零写；已在 `6` ⇒ `ALREADY_CANCELLING` 零写（重复点「取消」不产生第二条事件）。
--   写点形状与 op=4 同制：一条 CAS UPDATE（判定进 WHERE，⛔ 先查后写）+ 事件与序号水位同事务 + 一条审计行。
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_request_cancel`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_request_cancel`(
  IN p_run_id  BIGINT UNSIGNED,
  IN p_actor   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '活动态取消请求的唯一入口（人工轨，非 worker）：2 RUNNING→6 CANCELLING 把取消位递给持租约的 worker；1 QUEUED 且从未被领取⇒同事务收敛到 7 CANCELLED（⛔ 留无人能收口的死档）；终态拒、6 幂等零写'
BEGIN
  /** run 的 status 不在任何运行账号的列级清单内 ⇒ 除本过程与 ops_run_lifecycle 无第二条写路径 */
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_lease     DATETIME     DEFAULT NULL;
  DECLARE v_incident  BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_seq       BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_new_seq   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_rc        INT          DEFAULT 0;
  DECLARE v_ev_rc     INT          DEFAULT 0;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status`, `worker_owner`, `lease_until`, `last_event_seq`, `incident_id`
    INTO v_status, v_owner, v_lease, v_seq, v_incident
    FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
  ELSEIF p_actor IS NULL OR p_actor = '' THEN
    SET v_code = 'PRECONDITION_FAILED';
    SET v_reason = 'p_actor 必填（服务端身份 admin:<sa-token-uid>，⛔ 请求体/模型输出）';
  ELSEIF v_status IN (3, 4, 5, 7) THEN
    SET v_code = 'REFUSED_TERMINAL';
    SET v_reason = CONCAT('status=', v_status, ' 已终态 ⇒ 取消口⛔ 覆盖终态、⛔ 写事件（03 §4.3「不得重放终态」）');
  ELSEIF v_status = 6 THEN
    SET v_code = 'ALREADY_CANCELLING';
    SET v_reason = '取消请求已在途 ⇒ 零写回读（重复请求不产生第二条事件与审计行）';
  ELSEIF v_status = 2 THEN
    UPDATE mall.ops_diagnosis_run
       SET `status` = 6, `last_event_seq` = `last_event_seq` + 1
     WHERE id = p_run_id AND `status` = 2;
    SET v_rc = ROW_COUNT();
    IF v_rc = 0 THEN
      SET v_code = 'CONFLICT'; SET v_reason = '条件更新 0 行（并发里已被他人收口）';
    ELSE
      SET v_new_seq = v_seq + 1;
      INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
      VALUES (p_run_id, v_new_seq, 'run_cancelling', p_actor,
              JSON_OBJECT('actor', p_actor, 'from_status', 2, 'trigger', 'ops_request_cancel'));
      SET v_ev_rc = ROW_COUNT();
      INSERT INTO mall.ops_audit_event
            (incident_id, actor, `action`, before_state, after_state, detail, event_key)
      VALUES (v_incident, p_actor, 'CANCEL', '2', '6',
              JSON_OBJECT('run_id', p_run_id, 'trigger', 'POST /ops/diagnoses/{runId}/cancel'),
              CONCAT('run:', p_run_id, ':cancel:2'));
      SET v_ev_rc = v_ev_rc + ROW_COUNT();
      SET v_code = 'CANCEL_REQUESTED';
      SET v_reason = '取消位已递到 CANCELLING(6) ⇒ 收敛由 worker 观测后走 op=4 的 6→7';
      SET v_status = 6;
    END IF;
  ELSE
    -- v_status = 1 QUEUED：只有「从未被领取」（owner 与租约双空）才由本口当场收敛
    UPDATE mall.ops_diagnosis_run
       SET `status` = 6, `last_event_seq` = `last_event_seq` + 1
     WHERE id = p_run_id AND `status` = 1
       AND `worker_owner` IS NULL AND `lease_until` IS NULL;
    SET v_rc = ROW_COUNT();
    IF v_rc = 0 THEN
      SET v_code = 'CONFLICT';
      SET v_reason = '条件更新 0 行（并发里已被领取，或 QUEUED 却已带 owner/租约的畸形行 ⇒ 交恢复面）';
    ELSE
      INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
      VALUES (p_run_id, v_seq + 1, 'run_cancelling', p_actor,
              JSON_OBJECT('actor', p_actor, 'from_status', 1, 'trigger', 'ops_request_cancel'));
      SET v_ev_rc = ROW_COUNT();
      UPDATE mall.ops_diagnosis_run
         SET `status` = 7, `finished_at` = NOW(), `last_event_seq` = `last_event_seq` + 1
       WHERE id = p_run_id AND `status` = 6;
      SET v_new_seq = v_seq + 2;
      INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
      VALUES (p_run_id, v_new_seq, 'run_cancelled', p_actor,
              JSON_OBJECT('actor', p_actor, 'reason', '取消请求到达时无人领取 ⇒ 本口当场收敛'));
      SET v_ev_rc = v_ev_rc + ROW_COUNT();
      INSERT INTO mall.ops_audit_event
            (incident_id, actor, `action`, before_state, after_state, detail, event_key)
      VALUES (v_incident, p_actor, 'CANCEL', '1', '7',
              JSON_OBJECT('run_id', p_run_id, 'trigger', 'POST /ops/diagnoses/{runId}/cancel',
                          'converged_by', 'ops_request_cancel'),
              CONCAT('run:', p_run_id, ':cancel:1'));
      SET v_ev_rc = v_ev_rc + ROW_COUNT();
      SET v_code = 'CANCELLED_UNSTARTED';
      SET v_reason = 'QUEUED 无在途持有者 ⇒ 6 与 7 同事务提交（⛔ 不留谁也收不了口的 CANCELLING 死档）';
      SET v_status = 7;
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id,
         v_status AS actual_status, v_owner AS actual_owner, v_lease AS actual_lease_until,
         v_new_seq AS event_seq, v_rc AS affected_rows, v_ev_rc AS event_rows,
         CASE v_status WHEN 1 THEN 'QUEUED' WHEN 2 THEN 'RUNNING' WHEN 3 THEN 'DONE'
                       WHEN 4 THEN 'FAILED' WHEN 5 THEN 'INSUFFICIENT_EVIDENCE'
                       WHEN 6 THEN 'CANCELLING' WHEN 7 THEN 'CANCELLED' ELSE NULL END AS status_name;
END$$
DELIMITER ;

-- =====================================================================
-- §4 应用授权账本（一次 CALL ⇒ 按 seq 逐条 PREPARE/EXECUTE ⇒ 逐行回写结果）
--   执行器是 `SQL SECURITY INVOKER` ⇒ 它不给任何账号扩权，动态语句按调用者（root/DBA）的权限执行；
--   只有 1141/1147/1403 被跳过并记账，其余错误当场 RESIGNAL ⇒ 整份脚本中止（exit 1）——
--   于是「先撤后授」不可能带着没撤干净的宽泛授权跑到 §5（这条就是 03 §5 v1.12「有限容错」的落点）。
--   🔴 排在本节之前的 §3 已把十一枚例程建好（L0a-2 增两枚、L1a 增 ops_detect_upsert_incident）⇒ 这里的 GRANT EXECUTE 不会撞 1305。
-- =====================================================================
CALL `mall`.`ops_priv_executor_tmp`(@ops_applied, @ops_skipped);

-- 逐行落盘：每条 REVOKE/GRANT 的结果（撤销成功／本就不存在／失败）+ 错误码 + 时间
SELECT seq, tag, phase, status, errno, LEFT(errmsg, 120) AS errmsg, ran_at
  FROM ops_priv_ledger ORDER BY seq;

-- 三态计数与容错口径自证：applied / skipped / failed；⛔ skipped 只许由 1141/1147/1403 产生
-- ⚠️ 写法硬约束（本批实测 1137 `Can't reopen table`）：一条语句里**不能两次引用同一张 TEMPORARY 表**
--    ⇒ 下面一律单趟扫描 + SUM(条件)，⛔ 用一堆 (SELECT ... FROM ops_priv_ledger) 子查询拼读数。
SELECT @ops_applied AS applied_rows, @ops_skipped AS skipped_rows,
       COUNT(*) AS ledger_rows,
       SUM(status = 'SKIP_NO_SUCH_GRANT') AS skipped_ledger_rows,
       SUM(status = 'SKIP_NO_SUCH_GRANT' AND errno NOT IN (1141, 1147, 1403)) AS bad_skipped_rows,
       SUM(status NOT IN ('REVOKED', 'GRANTED', 'DONE', 'SKIP_NO_SUCH_GRANT')) AS failed_rows,
       SUM(errno IS NOT NULL AND errno NOT IN (0, 1141, 1147, 1403)) AS unexpected_errno_rows,
       IF(SUM(errno IS NOT NULL AND errno NOT IN (0, 1141, 1147, 1403)) = 0,
          'PASS 可以继续 §5', 'FAIL 存在非容错错误 ⇒ 判「权限迁移未成功」') AS gate
  FROM ops_priv_ledger;

-- 阳性对照（AGENTS.md §6.1：反证类读数必须配正向对照）：账本非空、且 REVOKE 段确实排在 GRANT 段之前
SELECT SUM(phase = 'revoke') AS revoke_rows, SUM(phase = 'grant') AS grant_rows,
       SUM(phase = 'sql') AS sql_rows,
       MIN(IF(phase = 'grant',  seq, NULL)) AS min_grant_seq,
       MAX(IF(phase = 'revoke', seq, NULL)) AS max_revoke_seq,
       IF(MIN(IF(phase = 'grant', seq, NULL)) > MAX(IF(phase = 'revoke', seq, NULL)),
          'PASS 先撤后授', 'FAIL 顺序倒了') AS order_gate
  FROM ops_priv_ledger;

-- =====================================================================
-- §5 授权迁移的强制后置校验（03 §5.2 六条；🔴 脚本 exit 0 不代表授权已生效，这六条才是判据）
--   本段**可单独执行**：只用 SELECT / SHOW，不依赖会话变量、临时表与 §0~§4 的任何残留状态。取法：
--     sed -n '/^-- §5 授权迁移的强制后置校验/,/^-- §6 清理/p' document/sql/upgrade-ops-user.sql > .qoder-tmp/s5.sql
--     docker exec -i cm-mysql mysql -uroot --comments --default-character-set=utf8mb4 mall < .qoder-tmp/s5.sql
--   ⛔ 逐列负向实测（真账号登录跑 SQL 拿 ERROR 1142）不在本段——那是驱动会话在 `OpsSchemaGuardIT` 里的判据
--      （03 §5.2-3 与卡 M1 ⑨~⑬）；本段只做「**有效权限自证**」：清单层每一处「没有」都要指到 §3 的某枚过程，
--      指不到就判「权限迁移未成功」。每条都带判读口径注释与阳性对照。
-- =====================================================================

-- ---------- §5-① 有效权限（含角色）：逐源列 + SHOW GRANTS 展开 ----------
-- 判读口径：四条 ops 账号在五个权限源里的**全部**行就是它们的最终有效权限；
--   全局 = `INFORMATION_SCHEMA.USER_PRIVILEGES`（🔴 8.0 没有 `GLOBAL_PRIVILEGES` 这张视图，写错会「查不到=没有」地假绿）、
--   库级 = `SCHEMA_PRIVILEGES`、表级 = `TABLE_PRIVILEGES`、列级 = `COLUMN_PRIVILEGES`（撤了表级不等于撤了列级，两张字典分开存）、
--   角色只认 `mysql.role_edges`（🔴 8.0 的 I_S 没有 `ROLE_ROLE_GRANTS`，那是 PG/DB2 的名字）；
--   🔴 **例程 EXECUTE 不在 I_S 里**：本批 8.0.46 实测 `information_schema` 里带 PRIVILEGE 的视图只有
--     COLUMN/SCHEMA/TABLE/USER 四张，`INFORMATION_SCHEMA.ROUTINE_PRIVILEGES` **不存在**（ERROR 1109 Unknown table），
--     真源是 **`mysql.procs_priv`**（列 Db / Routine_name / Routine_type / Proc_priv，GRANTEE 要自己拼 User@Host）。
--     03 §5.2-1 与卡 M1 ⑥ 把 `ROUTINE_PRIVILEGES` 列为「MySQL 8 的真名」是**错的** ——
--     照它写会正好落进文档自己警告的那类假绿形状（查询报错被 --force 吞掉 / 查不到 = 以为没有）。已就地用真源替代。
SHOW GRANTS FOR CURRENT_USER;

SELECT 'role_edges(ops 相关)' AS source, COUNT(*) AS rows_found
  FROM mysql.role_edges WHERE FROM_USER LIKE 'ops%' OR TO_USER LIKE 'ops%'
UNION ALL
SELECT 'default_roles(ops 相关)', COUNT(*)
  FROM mysql.default_roles WHERE User LIKE 'ops%'
UNION ALL
SELECT 'global_grants(ops 相关)', COUNT(*)
  FROM mysql.global_grants WHERE User LIKE 'ops%';

SELECT GRANTEE, SUBSTRING_INDEX(GRANTEE, '@', 1) AS user_name, source, scope,
       GROUP_CONCAT(privilege_type ORDER BY privilege_type SEPARATOR ',') AS privileges
  FROM (
        SELECT GRANTEE, 'USER_PRIVILEGES(全局)' AS source,
               '*.*' AS scope, PRIVILEGE_TYPE AS privilege_type
          FROM information_schema.USER_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%','ops_definer@%')
        UNION ALL
        SELECT GRANTEE, 'SCHEMA_PRIVILEGES(库级)', TABLE_SCHEMA, PRIVILEGE_TYPE
          FROM information_schema.SCHEMA_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%','ops_definer@%')
        UNION ALL
        SELECT GRANTEE, 'TABLE_PRIVILEGES(表级)', CONCAT(TABLE_SCHEMA, '.', TABLE_NAME), PRIVILEGE_TYPE
          FROM information_schema.TABLE_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%','ops_definer@%')
        UNION ALL
        SELECT GRANTEE, CONCAT('COLUMN_PRIVILEGES(列级:', PRIVILEGE_TYPE, ')'),
               CONCAT(TABLE_SCHEMA, '.', TABLE_NAME), COLUMN_NAME
          FROM information_schema.COLUMN_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%','ops_definer@%')
        UNION ALL
        SELECT CONCAT(User, '@', Host), 'procs_priv(例程 EXECUTE)',
               CONCAT(Db, '.', Routine_name), Proc_priv
          FROM mysql.procs_priv
         WHERE User IN ('ops_reader','ops_writer','ops_writer_admin','ops_definer')
  ) p
 GROUP BY GRANTEE, user_name, source, scope
 ORDER BY user_name, source, scope;

-- 阳性对照：列级源确实有行可读（⛔ 若整段为空，上面所有「没有」都不构成证据）
SELECT COUNT(*) AS column_privilege_rows_for_ops_writer
  FROM information_schema.COLUMN_PRIVILEGES WHERE REPLACE(GRANTEE, '\'', '') = 'ops_writer@%';

-- 逐账号 SHOW GRANTS（列清单只有这里展开得全 ⇒ 与上面的逐源读数交叉对上，⛔ 只目测其中一份）
SHOW GRANTS FOR 'ops_reader'@'%';
SHOW GRANTS FOR 'ops_writer'@'%';
SHOW GRANTS FOR 'ops_writer_admin'@'%';
SHOW GRANTS FOR 'ops_definer'@'%';

-- ---------- §5-② 角色激活口径（🔴 `mysql.global_variables` 这张表不存在，别照抄） ----------
-- 判读口径：`mandatory_roles` / `activate_all_roles_on_login` 只要不是空/OFF ⇒ 登录即激活的角色能把「已撤销」的
--   宽泛授权补回来，§2 的 S-01~S-04 只压住「默认角色」这一路 ⇒ 这两枚必须由部署口径保证。
-- ⚠️ 本批实测（8.0.46）：`performance_schema.global_variables` 里**只有上面两枚**；
--   03 §5.2-2 写的第三枚 `default_role` 不是全局变量，它是**按账号**存的（`mysql.user.Default_role` 一列 +
--   `mysql.default_roles` 一张表）⇒ 所以分成两条查询：变量一条、账号一条，⛔ 拿三枚变量名一起查（少一行还当「没有」= 假绿）。
SELECT VARIABLE_NAME, VARIABLE_VALUE,
       IF(VARIABLE_NAME = 'activate_all_roles_on_login' AND UPPER(VARIABLE_VALUE) <> 'OFF', 'FAIL 登录即激活全部角色',
          IF(VARIABLE_NAME = 'mandatory_roles' AND VARIABLE_VALUE <> '', 'FAIL 有强制角色', 'PASS')) AS verdict
  FROM performance_schema.global_variables
 WHERE VARIABLE_NAME IN ('mandatory_roles', 'activate_all_roles_on_login')
 ORDER BY VARIABLE_NAME;

-- 每个账号的默认角色（S-01~S-04 的效果在这里落读数；⛔ 只看当前会话启用了哪些角色会漏这一路）
-- ⚠️ 本批实测（8.0.46）：`mysql.user` **没有** Default_role 这一列（SELECT 它报 1054），
--   `performance_schema.global_variables` 里也只有 mandatory_roles / activate_all_roles_on_login 两枚、⛔ `default_role`；
--   默认角色的真源只有 `mysql.default_roles` 一张表 ⇒ **账号在该表 0 行 == DEFAULT ROLE NONE**（S-01~S-04 的落点）。
--   03 §5.2-2 那句「三变量」按现值只能查到两枚，第三枚要按表查 —— 照抄会「查不到=没有」地假绿，已就地改形制。
SELECT u.User, u.Host,
       (SELECT COUNT(*) FROM mysql.default_roles dr
         WHERE dr.USER = u.User AND dr.HOST = u.Host) AS default_role_rows_expected_0,
       IF((SELECT COUNT(*) FROM mysql.default_roles dr
            WHERE dr.USER = u.User AND dr.HOST = u.Host) = 0,
          'PASS 登录不激活任何角色', 'FAIL 有默认激活角色') AS verdict
  FROM mysql.user u
 WHERE u.User IN ('ops_reader','ops_writer','ops_writer_admin','ops_definer')
 ORDER BY u.User;

-- 角色成员关系（mysql.role_edges 才是 8.0 的真源；这里必须是 0 行，否则 §5-① 的逐源列要重算）
SELECT COUNT(*) AS role_edge_rows_expected_0 FROM mysql.role_edges;
SELECT User, Host, DEFAULT_ROLE_USER, DEFAULT_ROLE_HOST FROM mysql.default_roles WHERE User LIKE 'ops%';

-- ---------- §5-③ 被撤的列 ↔ 合法写入入口 对照表 ----------
-- 判读口径：一行 = 「某账号在某表上对某列、某一条权限pchannel（Insert / Update 是两条独立pchannel，03 §5 v1.14①）
--   的直接权限应当是什么」+「这一列的唯一合法写入入口是 §3 的哪枚例程 / §2 的哪条 GRANT」。
--   expect=absent ⇒ 列级源查不到、且表级也没有兜底；expect=present ⇒ 查得到（这些行就是**阳性对照**，
--   ⛔ 整张表全是 absent 的话「一条也没查到」根本不构成证据，AGENTS.md §6.1）。
--   两个权限源的分工（本批实测出来的坑）：`information_schema.TABLE_PRIVILEGES` 把**列级**授权也展开成表级行
--     （GRANT UPDATE (a,b) 在里面同样出现一行 Update）⇒ ⛔ 拿它判「表级兜底」会把每一条 absent 判成 FAIL；
--     `mysql.tables_priv` 才把两级分开存：表级在 `Table_priv` 集合里、列级的存在 `mysql.columns_priv`（= I_S.COLUMN_PRIVILEGES）里，
--     而 `Column_priv` 集合只是「这张表上有哪些权限走过列级」的摘要、⛔ 不带列名 ⇒ 拿它判某一列会误报（本批第一版就栽在这，39 行假 FAIL）。
--   所以本段：某一列某一条通道看 `COLUMN_PRIVILEGES`（03 §5.2-1 点名的那张），表级兜底只看 `mysql.tables_priv.Table_priv`。
--   🔴 MO-M3d 追加（2026-10-15）：incident 的两列 SELECT 是**归并 UPDATE 的前置**（WHERE 列需 SELECT，G-52 补）——
--      加它们不破任何既有 absent 断言（同列不同 pchannel：读得到 ≠ 写得动），下表两行 present 即其阳性对照。
DROP TEMPORARY TABLE IF EXISTS `mall`.`ops_priv_map_tmp`;
CREATE TEMPORARY TABLE `mall`.`ops_priv_map_tmp` (
  grantee VARCHAR(64), table_name VARCHAR(64), column_name VARCHAR(64),
 pchannel CHAR(6), expect VARCHAR(8), entry VARCHAR(96));
INSERT INTO `mall`.`ops_priv_map_tmp` (grantee, table_name, column_name, pchannel, expect, entry) VALUES
 -- plan 的审批族：两条pchannel都必须是空的（v1.13 撤 UPDATE、v1.14 连 INSERT 一起收）
 ('ops_writer','ops_repair_plan','status','Update','absent','ops_plan_transition'),
 ('ops_writer','ops_repair_plan','status','Insert','absent','DDL 默认 1 PLAN_READY'),
 ('ops_writer','ops_repair_plan','approval_eligible','Insert','absent','ops_plan_transition 发 / ops_approve_plan 消费'),
 ('ops_writer','ops_repair_plan','approval_eligible','Update','absent','同上'),
 ('ops_writer','ops_repair_plan','approved_by','Insert','absent','ops_approve_plan'),
 ('ops_writer','ops_repair_plan','approved_at','Insert','absent','ops_approve_plan'),
 ('ops_writer','ops_repair_plan','approved_command_digest','Insert','absent','ops_approve_plan（NULL→值 单向条件写）'),
 ('ops_writer','ops_repair_plan','approved_command_digest','Update','absent','ops_approve_plan'),
 ('ops_writer','ops_repair_plan','params','Insert','absent','ops_run_draft_plan（L0a-2 起草唯一入口）'),
 ('ops_writer','ops_repair_plan','status','Select','present','G-28 表级 SELECT（读得到≠写得动，阳性对照）'),
 -- run 的生命周期列与预算列
 ('ops_writer','ops_diagnosis_run','budget_limit','Update','absent','ops_budget_apply(op=5)'),
 ('ops_writer','ops_diagnosis_run','budget_limit','Insert','absent','DDL 默认 2.0000'),
 ('ops_writer','ops_diagnosis_run','budget_reserved','Update','absent','ops_budget_apply(op=1/2/3)'),
 ('ops_writer','ops_diagnosis_run','budget_settled','Update','absent','ops_budget_apply(op=2)'),
 ('ops_writer','ops_diagnosis_run','budget_overrun','Update','absent','ops_budget_apply(op=2 超额同事务置 1)'),
 ('ops_writer','ops_diagnosis_run','last_event_seq','Update','absent','ops_event_append / ops_run_lifecycle(op=4) / ops_budget_apply'),
 ('ops_writer','ops_diagnosis_run','last_event_seq','Insert','absent','DDL 默认 0'),
 ('ops_writer','ops_diagnosis_run','worker_owner','Update','absent','ops_run_lifecycle(op=1/3)'),
 ('ops_writer','ops_diagnosis_run','lease_until','Update','absent','ops_run_lifecycle(op=1/2/3)'),
 ('ops_writer','ops_diagnosis_run','fence','Update','absent','ops_run_lifecycle（递增只在领取与夺权）'),
 ('ops_writer','ops_diagnosis_run','status','Update','absent','ops_run_lifecycle / ops_request_cancel'),
 ('ops_writer','ops_diagnosis_run','status','Insert','absent','DDL 默认 1 QUEUED'),
 ('ops_writer','ops_diagnosis_run','finished_at','Update','absent','ops_run_lifecycle(op=4)'),
 ('ops_writer','ops_diagnosis_run','diagnosis','Update','absent','ops_run_lifecycle(op=4) 终态快照（L0a）'),
 -- 事件表：账务五列普通账号既插不进也改不动
 ('ops_writer','ops_diagnosis_event','event_class','Insert','absent','ops_budget_apply 写 2；普通事件取 DDL 默认 1'),
 ('ops_writer','ops_diagnosis_event','reservation_id','Insert','absent','ops_budget_apply'),
 ('ops_writer','ops_diagnosis_event','budget_event_kind','Insert','absent','ops_budget_apply（kind 由 op 映射）'),
 ('ops_writer','ops_diagnosis_event','price_table_version','Insert','absent','ops_budget_apply'),
 ('ops_writer','ops_diagnosis_event','fx_rate_version','Insert','absent','ops_budget_apply'),
 ('ops_writer','ops_diagnosis_event','payload','Insert','present','G-27 列级 INSERT'),
 ('ops_writer','ops_diagnosis_event','seq','Insert','present','G-27 列级 INSERT（值仍需 §3.5 分配）'),
 -- 追加式三表：Update / Delete 从未授予任何运行账号
 ('ops_writer','ops_audit_event','detail','Update','absent','只增不改（G-30 只 SELECT+INSERT）'),
 ('ops_reader','ops_audit_event','action','Select','present','G-138 只读 SELECT（质量账本误报原因聚合）'),
 ('ops_writer','ops_incident_evidence','payload','Insert','present','G-22（检测器直写；诊断期走 ops_run_append_evidence）'),
 ('ops_writer','ops_incident_evidence','payload','Update','absent','只增不改（G-22）'),
 ('ops_writer','ops_incident_evidence','payload','Delete','absent','只增不改（G-22）'),
 -- incident：mall-ai 改不动 status；admin 走列级 UPDATE（03 §5 v1.16 定界，⛔ 推广到别的表）
 ('ops_writer','ops_incident','status','Insert','absent','DDL 默认 1 OPEN'),
 ('ops_writer','ops_incident','status','Update','absent','ops_writer_admin 的列级 UPDATE（G-42）'),
 -- 🔴 MO-M3d（D92 第四轮）：G-21 归并 UPDATE 的 WHERE 列需 SELECT 才能用 —— 三行 present 是阳性对照，
 --    与上面两条 absent 并存不矛盾（同一列，读得到 ≠ 写得动；pchannel 分开）。
 ('ops_writer','ops_incident','fingerprint','Select','present','G-52（归并 UPDATE 的 WHERE 列前置）'),
 ('ops_writer','ops_incident','status','Select','present','G-52（同上；⛔ 与上面 status 的 Insert/Update=absent 并存）'),
 ('ops_writer','ops_incident','detect_count','Select','present','G-52（SET 自读：detect_count=detect_count+1 的读侧）'),
 ('ops_writer_admin','ops_incident','status','Update','present','G-42（incident 不承担审批/预算语义）'),
 -- 🔴 E-P2：指派口只多 owner_admin_id 一列 UPDATE；title 仍被拒，证明是列级授权而非放开整表。
 ('ops_writer_admin','ops_incident','owner_admin_id','Update','present','G-135 列级 UPDATE（指派口）'),
 ('ops_writer_admin','ops_incident','title','Update','absent','G-42 只授 status/resolved_at；G-135 只授 owner_admin_id'),
 -- 🔴 E-P5：人工报障业务域覆盖列只给 admin 列级 INSERT；检测器不写、任何账号不可 UPDATE 该列。
 ('ops_writer_admin','ops_incident','domain_override','Insert','present','G-137 列级 INSERT（人工报障 domain）'),
 ('ops_writer_admin','ops_incident','domain_override','Update','absent','G-137 只授 INSERT；G-42/G-135 不含该列'),
 ('ops_writer','ops_incident','domain_override','Insert','absent','G-20 不含 domain_override（检测器不写）'),
 -- 🔴 E-P2：负责人展示名 LEFT JOIN 读 ums_admin 恰好三列（present 阳性对照）；password 等无关列仍 absent。
 ('ops_reader','ums_admin','id','Select','present','G-136 列级 SELECT（负责人回读）'),
 ('ops_reader','ums_admin','username','Select','present','G-136 列级 SELECT（负责人展示名）'),
 ('ops_reader','ums_admin','nick_name','Select','present','G-136 列级 SELECT（负责人昵称）'),
 ('ops_reader','ums_admin','password','Select','absent','G-136 只授 id/username/nick_name'),
 ('ops_writer_admin','ums_admin','id','Select','present','G-136 列级 SELECT（负责人回读）'),
 ('ops_writer_admin','ums_admin','username','Select','present','G-136 列级 SELECT（负责人展示名）'),
 ('ops_writer_admin','ums_admin','nick_name','Select','present','G-136 列级 SELECT（负责人昵称）'),
 ('ops_writer_admin','ums_admin','password','Select','absent','G-136 只授 id/username/nick_name'),
 -- admin：plan 无任何写pchannel；execution 冻结列不可改、但 INSERT 时写得进
 ('ops_writer_admin','ops_repair_plan','status','Update','absent','ops_plan_transition / ops_approve_plan'),
 ('ops_writer_admin','ops_repair_plan','status','Insert','absent','admin 不创建计划（03 §5 v1.14①）'),
 ('ops_writer_admin','ops_repair_plan','approval_eligible','Update','absent','ops_plan_transition'),
 ('ops_writer_admin','ops_repair_plan','approved_command_digest','Update','absent','ops_approve_plan'),
 ('ops_writer_admin','ops_repair_execution','action','Update','absent','冻结列：只许 INSERT 时写定（G-47）'),
 ('ops_writer_admin','ops_repair_execution','params_digest','Update','absent','冻结列（G-47）'),
 ('ops_writer_admin','ops_repair_execution','params_snapshot','Update','absent','冻结列（G-47）· ops_lock_execution_auth 只读返回'),
 ('ops_writer_admin','ops_repair_execution','idempotency_key','Update','absent','冻结列（G-47）'),
 ('ops_writer_admin','ops_repair_execution','action','Insert','present','G-47 冻结写入（阳性对照）'),
 ('ops_writer_admin','ops_repair_execution','status','Update','present','G-48 列级 UPDATE（终态推进）'),
 ('ops_writer_admin','ops_repair_execution','fence','Update','present','G-48 列级 UPDATE'),
 -- 🔴 MO-M5e（D92 第五轮）：admin 建 run 的列级 INSERT（镜像 G-24）——present 是阳性对照，
 --    与同列 status/Insert=absent 并存不矛盾（同列不同 pchannel：建得出行 ≠ 能指定状态/预算初值）。
 ('ops_writer_admin','ops_diagnosis_run','incident_id','Insert','present','G-85 列级 INSERT（建 run 四列：incident_id/trace_id/queue_deadline_at/convergence_deadline_at）'),
 ('ops_writer_admin','ops_diagnosis_run','status','Insert','absent','DDL 默认 1 QUEUED（G-85 不含 status）'),
 -- 🔴 MO-D104-5：admin 想取消也**直写不动** status ⇒ 取消只能走 §3.8 那枚受控过程（本行就是那条前提的现证）
 ('ops_writer_admin','ops_diagnosis_run','status','Update','absent','ops_request_cancel（取消请求）/ ops_run_lifecycle（worker 收口）'),
 ('ops_writer_admin','ops_diagnosis_run','budget_limit','Insert','absent','DDL 默认 2.0000（G-85 不含预算列；op=5 才可改）'),
 -- 🔴 MO-D104-PRIV（D92 第十一轮）：报障口的列级 SELECT 恰好两列（present 是阳性对照）；
 --    同一张表的其它列仍 absent ⇒ 证明是列级授权、不是顺手放开整表（反向读 1143，IT 承重）。
 ('ops_writer_admin','oms_order','id','Select','present','G-87 列级 SELECT（报障口的选择列）'),
 ('ops_writer_admin','oms_order','order_sn','Select','present','G-87 列级 SELECT（报障口的 WHERE 列）'),
 ('ops_writer_admin','oms_order','member_username','Select','absent','G-87 只授 id/order_sn；读整行仍 1143'),
 -- 定义者：过程体需要的列必须给到（否则任何调用者都报 1142/1370）
 ('ops_definer','ops_repair_plan','status','Update','present','G-60 §3.3/§3.4 的条件写'),
 ('ops_definer','ops_diagnosis_run','budget_currency','Update','present','G-61 op=5 四道门里同事务写币种（D-M1e-2 补漏：缺它则成功支路 1143）'),
 ('ops_definer','ops_repair_execution','fence','Update','present','G-64 列级 UPDATE 即够 SELECT FOR UPDATE（实测）'),
 ('ops_definer','ops_diagnosis_event','event_class','Insert','present','G-62 表级 INSERT（账务事件）'),
 ('ops_definer','ops_incident','status','Update','absent','定义者⛔ 碰 incident（最小权限自证）'),
 ('ops_definer','oms_order','order_id','Update','absent','定义者⛔ 碰业务表（红线）'),
 ('ops_reader','ops_repair_plan','status','Update','absent','只读账号零写（§5-③ 之外的全局自证见 ①）');

SELECT m.grantee, m.table_name, m.column_name, m.pchannel, m.expect, m.entry,
       IF(cp.COLUMN_NAME IS NULL, 'no', 'yes') AS column_priv,
       IFNULL(tp.Table_priv, '-') AS table_level_privs,
       CASE WHEN m.expect = 'absent'  AND cp.COLUMN_NAME IS NULL
                 AND (tp.Table_priv IS NULL
                      OR NOT FIND_IN_SET(m.pchannel, tp.Table_priv)) THEN 'PASS'
            WHEN m.expect = 'present' AND (cp.COLUMN_NAME IS NOT NULL
                 OR (tp.Table_priv IS NOT NULL AND FIND_IN_SET(m.pchannel, tp.Table_priv))) THEN 'PASS'
            ELSE 'FAIL' END AS verdict
  FROM `mall`.`ops_priv_map_tmp` m
  LEFT JOIN information_schema.COLUMN_PRIVILEGES cp
    ON REPLACE(cp.GRANTEE, '\'', '') = CONCAT(m.grantee, '@%') AND cp.TABLE_SCHEMA = 'mall'
   AND cp.TABLE_NAME = m.table_name AND cp.COLUMN_NAME = m.column_name
   AND cp.PRIVILEGE_TYPE = m.pchannel
  LEFT JOIN mysql.tables_priv tp
    ON tp.USER = m.grantee AND tp.HOST = '%' AND tp.Db = 'mall' AND tp.Table_name = m.table_name
 ORDER BY m.grantee, m.table_name, m.column_name, m.pchannel;

SELECT COUNT(*) AS mapping_rows,
       SUM(expect = 'present') AS positive_control_rows,
       SUM(verdict = 'FAIL')   AS fail_rows,
       IF(SUM(verdict = 'FAIL') = 0, 'PASS 对照表全过', 'FAIL ⇒ 判「权限迁移未成功」，M6/M7 真实执行不得开工') AS gate
  FROM (
        SELECT m.grantee, m.expect,
               CASE WHEN m.expect = 'absent'  AND cp.COLUMN_NAME IS NULL
                         AND (tp.Table_priv IS NULL
                              OR NOT FIND_IN_SET(m.pchannel, tp.Table_priv)) THEN 'PASS'
                    WHEN m.expect = 'present' AND (cp.COLUMN_NAME IS NOT NULL
                         OR (tp.Table_priv IS NOT NULL AND FIND_IN_SET(m.pchannel, tp.Table_priv))) THEN 'PASS'
                    ELSE 'FAIL' END AS verdict
          FROM `mall`.`ops_priv_map_tmp` m
          LEFT JOIN information_schema.COLUMN_PRIVILEGES cp
            ON REPLACE(cp.GRANTEE, '\'', '') = CONCAT(m.grantee, '@%') AND cp.TABLE_SCHEMA = 'mall'
           AND cp.TABLE_NAME = m.table_name AND cp.COLUMN_NAME = m.column_name
           AND cp.PRIVILEGE_TYPE = m.pchannel
          LEFT JOIN mysql.tables_priv tp
            ON tp.USER = m.grantee AND tp.HOST = '%' AND tp.Db = 'mall' AND tp.Table_name = m.table_name
  ) x;

-- ---------- §5-④ 例程定义核对（7 过程 + 1 函数；定义者 / 无事务控制语句 / 函数无写副作用） ----------
-- 判读口径：八行、定义者全 = ops_definer@%、SECURITY_TYPE 全 = DEFINER；
--   函数那行必须 READS SQL DATA + NOT DETERMINISTIC（03 §5.1 v1.14-⑧，⛔ 谎报 DETERMINISTIC/NO SQL）；
--   带【硬】标记的三列（有写 / 有事务控制 / 摘要规则可见）逐条按预期取值。
SELECT ROUTINE_NAME, ROUTINE_TYPE, DEFINER, SECURITY_TYPE, SQL_DATA_ACCESS, IS_DETERMINISTIC,
       LOCATE('digest_algo_version', ROUTINE_DEFINITION) > 0
          OR ROUTINE_DEFINITION REGEXP "'v[0-9]'"                          AS digest_rule_version_visible,
       ROUTINE_DEFINITION REGEXP '(^|[^A-Za-z_])(COMMIT|ROLLBACK|SAVEPOINT)([^A-Za-z_]|$)
                                  |START[[:space:]]+TRANSACTION'            AS has_txn_control,
       ROUTINE_DEFINITION REGEXP '(^|[^A-Za-z_])(INSERT|UPDATE|DELETE)([^A-Za-z_]|$)
                                  |REPLACE[[:space:]]+INTO
                                  |(CREATE|DROP)[[:space:]]+(TABLE|PROCEDURE|FUNCTION|USER|ROLE)'
                                                                            AS has_write_statement,
       LENGTH(ROUTINE_DEFINITION) AS def_bytes,
       SHA2(CONCAT(IFNULL(ROUTINE_DEFINITION,''), '|', DEFINER, '|', SECURITY_TYPE), 256) AS def_sha256
  FROM information_schema.ROUTINES
 WHERE ROUTINE_SCHEMA = 'mall'
   AND ROUTINE_NAME IN ('ops_compute_command_digest','ops_lock_execution_auth','ops_approve_plan',
                        'ops_plan_transition','ops_event_append','ops_run_lifecycle','ops_budget_apply',
                        'ops_request_cancel')
 ORDER BY ROUTINE_TYPE DESC, ROUTINE_NAME;

-- 阳性对照（AGENTS.md §6.2 变异证明的静态版）：证明上面两条 REGEXP 真的能抓到，不是恒假
SELECT 'BEGIN SET a=1; COMMIT; END'        REGEXP '(^|[^A-Za-z_])(COMMIT|ROLLBACK|SAVEPOINT)([^A-Za-z_]|$)' AS txn_scan_must_be_1,
       'BEGIN INSERT INTO t VALUES (1); END' REGEXP '(^|[^A-Za-z_])(INSERT|UPDATE|DELETE|REPLACE|DROP|CREATE)([^A-Za-z_]|$)' AS write_scan_must_be_1,
       'BEGIN SELECT 1 INTO a; END'          REGEXP '(^|[^A-Za-z_])(INSERT|UPDATE|DELETE|REPLACE|DROP|CREATE)([^A-Za-z_]|$)' AS read_only_should_be_0;

-- 八枚受控对象的在册核对（03 §5.1 前言的唯一口径；⛔ 沿用「3 过程」旧口径就是少核一枚）
-- ⚠️ 本节跑在 §6 之前 ⇒ 两枚临时工装此时**仍在册**（`ops_preflight_tmp` / `ops_priv_executor_tmp`），
--    所以这里的期望是「受控 7+1 全在 + 临时 2 在」；§6 DROP 之后还有一段复测，两段的期望值不同，⛔ 混着判读。
SELECT (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_TYPE='PROCEDURE'
         AND ROUTINE_NAME IN ('ops_lock_execution_auth','ops_approve_plan','ops_plan_transition',
                              'ops_event_append','ops_budget_apply','ops_run_lifecycle',
                              'ops_request_cancel')) AS controlled_procs_expected_7,
       (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_TYPE='FUNCTION'
         AND ROUTINE_NAME = 'ops_compute_command_digest') AS controlled_func_expected_1,
       (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'
         AND ROUTINE_NAME IN ('ops_preflight_tmp','ops_priv_executor_tmp')) AS tmp_tools_still_present_expected_2,
       (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall') AS all_routines_in_mall_expected_10;

-- 🔴 例程字符序「三件同批」闸（D-M1e2-1；M1f 只量 COLLATION_CONNECTION 就宣布「对象可用」是假绿，口径已改成三件同批）
--   ① PARAMETERS.COLLATION_NAME = 形参/返回值的真字符序（**跟的是库默认，不跟 collation_connection**，本批实测）
--   ② ROUTINES.COLLATION_CONNECTION = §3 开头 SET NAMES 钉的那枚
--   ③ 库默认只作**对照**用：它若是 0900 而 ① 仍全 unicode_ci ⇒ 证明对象不再依赖「这台机的库默认恰好对」这种运气
SELECT (SELECT COUNT(*) FROM information_schema.PARAMETERS
         WHERE SPECIFIC_SCHEMA='mall' AND COLLATION_NAME IS NOT NULL)          AS string_iface_expected_13,
       (SELECT COUNT(*) FROM information_schema.PARAMETERS
         WHERE SPECIFIC_SCHEMA='mall' AND COLLATION_NAME IS NOT NULL
           AND COLLATION_NAME <> 'utf8mb4_unicode_ci')                          AS wrong_collation_iface_expected_0,
       (SELECT GROUP_CONCAT(DISTINCT COLLATION_CONNECTION) FROM information_schema.ROUTINES
         WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME LIKE 'ops_%'
           AND ROUTINE_NAME NOT LIKE '%\_tmp')                                  AS routine_cc_expected_unicode_ci,
       (SELECT DEFAULT_COLLATION_NAME FROM information_schema.SCHEMATA
         WHERE SCHEMA_NAME='mall')                                              AS db_default_只作对照,
       (SELECT GROUP_CONCAT(DISTINCT COLLATION_NAME) FROM information_schema.COLUMNS
         WHERE TABLE_SCHEMA='mall' AND TABLE_NAME LIKE 'ops_%'
           AND COLLATION_NAME IS NOT NULL)                                      AS ops_columns_expected_unicode_ci;

-- 🔴 真调用一发（三件同批的第三件：⛔ 拿 SHOW CREATE 当「可用」）——传一个⛔ 不存在的 execution_id，
--    这一发同时是 D-M1e-3 的读数：期望 auth_code=NO_SUCH_EXECUTION 且 auth_ok=0（修复前这里回 AUTH_OK / auth_ok=1 且依据全 NULL）。
--    口径：本脚本把结果集打回执行方，勾账由执行会话对本日志输出做（判据 = 该列逐字等于 NO_SUCH_EXECUTION），
--    行为级断言在 OpsRoutineBehaviorIT 里做（AGENTS.md §6.1 阳性对照 = 同一条 CALL 换成真实在位的行）。
CALL `mall`.`ops_lock_execution_auth`(18446744073709551615, 1, 1, 1, 0);

-- EXECUTE 逐枚对账（运行账号只许 EXECUTE；定义者自己也要 EXECUTE，⛔ 否则任何调用者含 root 都报 1370）
-- 真源 = `mysql.procs_priv`（🔴 本批实测 `information_schema.ROUTINE_PRIVILEGES` 在 8.0.46 里不存在 ⇒ 见 §5-① 的口径注）
SELECT CONCAT(p.User, '@', p.Host) AS grantee, p.Routine_name, p.Routine_type, p.Proc_priv,
       CONCAT(p.Db, '.', p.Routine_name) AS routine,
       IF(p.User = 'ops_definer', '定义者自授（1370 坑）', '运行账号入口') AS why
  FROM mysql.procs_priv p
 WHERE p.Db = 'mall' AND p.Routine_name LIKE 'ops_%'
 ORDER BY p.Routine_name, grantee;

-- 运行账号⛔ 有 CREATE/ALTER ROUTINE（不能自己改存储过程 = DEFINER 三条之①的另一半）
-- 判读口径：两条都必须 **0 行**（全局源与库级源各查一遍——R-63/R-64 撤的是 `ON mall.*` 即库级那一档）。
--   ⚠️ 本批实测 1054：`information_schema.USER_PRIVILEGES` 只有 GRANTEE / PRIVILEGE_TYPE / IS_GRANTABLE 三列，
--      ⛔ 没有 TABLE_SCHEMA（库级那一档在 SCHEMA_PRIVILEGES 里，两张分开查）。
SELECT GRANTEE, '全局(USER_PRIVILEGES)' AS source, PRIVILEGE_TYPE, 'FAIL 运行账号能改例程定义' AS verdict
  FROM information_schema.USER_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND PRIVILEGE_TYPE IN ('Create Routine', 'Alter Routine')
UNION ALL
SELECT GRANTEE, '库级(SCHEMA_PRIVILEGES)', PRIVILEGE_TYPE, 'FAIL 运行账号能改例程定义'
  FROM information_schema.SCHEMA_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND PRIVILEGE_TYPE IN ('Create Routine', 'Alter Routine');

-- ---------- §5-⑤ 序号 / 账务 / 审批 / 追加式的「唯一入口」自证（定义级证据；活证在 IT） ----------
-- 判读口径：本节证明「授权清单里没有第二条写路径」；「调用方回滚 ⇒ 该过程写的一切一起消失」= Spring 事务
--   集成测试（03 §5.1 v1.16⑦ 的逐过程 × 三条验收 × 事务边界 = 24 格表）⛔ 不在这份 SQL 里，属驱动会话 IT 档。
--   ⚠️ 写法约束：这四条一律**单表单趟**（同一条语句两次引用同一 TEMPORARY 表会撞 1137；
--      而 information_schema 的联合视图一旦带跨表子查询就容易踩到不存在的列名 ⇒ 逐条拆开，读数目视可得）。
SELECT '普通事件序号与账务序号的共同水位 last_event_seq' AS subject,
       COUNT(*) AS runtime_write_privilege_rows_expected_0
  FROM information_schema.COLUMN_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = 'ops_diagnosis_run'
   AND COLUMN_NAME = 'last_event_seq'
   AND PRIVILEGE_TYPE IN ('Update', 'Insert');

SELECT '预算聚合四列（budget_limit/reserved/settled/overrun）' AS subject,
       COUNT(*) AS runtime_write_privilege_rows_expected_0
  FROM information_schema.COLUMN_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = 'ops_diagnosis_run'
   AND COLUMN_NAME IN ('budget_limit', 'budget_reserved', 'budget_settled', 'budget_overrun')
   AND PRIVILEGE_TYPE IN ('Update', 'Insert');

SELECT 'plan 审批族五列（两条通道都要空：UPDATE 与 INSERT）' AS subject,
       COUNT(*) AS runtime_column_rows_expected_0
  FROM information_schema.COLUMN_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = 'ops_repair_plan'
   AND COLUMN_NAME IN ('status', 'approved_by', 'approved_at', 'approved_command_digest', 'approval_eligible');

SELECT 'plan 表级 INSERT/UPDATE（表级兜底也要没有）' AS subject,
       COUNT(*) AS runtime_table_rows_expected_0
  FROM information_schema.TABLE_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = 'ops_repair_plan'
   AND PRIVILEGE_TYPE IN ('Insert', 'Update');

SELECT '追加式三表 + 回执表的 UPDATE/DELETE（从未授予）' AS subject,
       COUNT(*) AS runtime_rows_expected_0
  FROM information_schema.TABLE_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall'
   AND TABLE_NAME IN ('ops_audit_event', 'ops_diagnosis_event', 'ops_incident_evidence', 'ops_reconcile_receipt')
   AND PRIVILEGE_TYPE IN ('Update', 'Delete');

SELECT '账务五列（event_class/reservation_id/kind/两个版本）' AS subject,
       COUNT(*) AS runtime_column_rows_expected_0
  FROM information_schema.COLUMN_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = 'ops_diagnosis_event'
   AND COLUMN_NAME IN ('event_class', 'reservation_id', 'budget_event_kind',
                       'price_table_version', 'fx_rate_version');

SELECT 'execution 冻结八列的 UPDATE（只许 INSERT 时写定）' AS subject,
       COUNT(*) AS runtime_update_rows_expected_0
  FROM information_schema.COLUMN_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') IN ('ops_reader@%','ops_writer@%','ops_writer_admin@%')
   AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = 'ops_repair_execution'
   AND COLUMN_NAME IN ('plan_id', 'plan_version', 'order_id', 'action', 'params_snapshot',
                       'params_digest', 'preconditions_snapshot', 'idempotency_key')
   AND PRIVILEGE_TYPE = 'Update';

SELECT '入口例程的 EXECUTE 行数（序号双入口 + 预算 + 审批 + 迁移 + 授权锁 + 取消请求）' AS subject,
       COUNT(*) AS execute_grant_rows,
       COUNT(DISTINCT Routine_name) AS distinct_entry_routines_expected_7
  FROM mysql.procs_priv
 WHERE Db = 'mall'
   AND Routine_name IN ('ops_event_append', 'ops_run_lifecycle', 'ops_budget_apply',
                        'ops_approve_plan', 'ops_plan_transition', 'ops_lock_execution_auth',
                        'ops_request_cancel');

-- ---------- §5-⑥ 定义者账户（独立 + 最小权限 + 口令不给出 + ACCOUNT LOCK） ----------
-- 判读口径：ops_definer 的全部授权应恰好等于 §2 G-60~G-76 那批；多一条（尤其库级/全局/业务表）就是「扩权」。
-- 🔴 判据分两轨（本批实测第一版把这一格写反了：对四枚账号一律要 account_locked='Y'，
--    于是三枚运行账号各挂一条「FAIL 定义者账户可登录」——真缺的是 CASE，不是权限）
SELECT User, Host, account_locked, password_expired, plugin,
       IF(User = 'ops_definer',
          IF(account_locked = 'Y', 'PASS 定义者无法登录，仅作 DEFINER 上下文', 'FAIL 定义者账户可登录'),
          IF(account_locked = 'N', 'PASS 运行账号可登录（口令由 §1 注入）', 'FAIL 运行账号被锁 ⇒ 链路跑不动')) AS verdict
  FROM mysql.user WHERE User IN ('ops_reader','ops_writer','ops_writer_admin','ops_definer') ORDER BY User;

SELECT GRANTEE, TABLE_NAME, PRIVILEGE_TYPE
  FROM information_schema.TABLE_PRIVILEGES
 WHERE REPLACE(GRANTEE, '\'', '') = 'ops_definer@%' ORDER BY TABLE_NAME, PRIVILEGE_TYPE;

SELECT '定义者在全局/库级上的授权' AS subject,
       (SELECT COUNT(*) FROM information_schema.USER_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') = 'ops_definer@%' AND PRIVILEGE_TYPE <> 'USAGE') AS global_rows_expected_0,
       (SELECT COUNT(*) FROM information_schema.SCHEMA_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') = 'ops_definer@%') AS schema_rows_expected_0,
       (SELECT COUNT(*) FROM information_schema.COLUMN_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') = 'ops_definer@%') AS column_rows_expected_0,
       (SELECT COUNT(*) FROM information_schema.TABLE_PRIVILEGES
         WHERE REPLACE(GRANTEE, '\'', '') = 'ops_definer@%' AND PRIVILEGE_TYPE IN ('Delete','Drop','Grant Option','Create')) AS dangerous_rows_expected_0;

-- =====================================================================
-- §6 清理临时工装（⛔ 留在库里就是两个可被反复调用的宽权限过程；表是 TEMPORARY 也会随手消，但显式 DROP 好读）
--   中途失败的补法：DROP PROCEDURE mall.ops_preflight_tmp, mall.ops_priv_executor_tmp;
--                   DROP TEMPORARY TABLE mall.ops_priv_ledger, mall.ops_priv_map_tmp;
--                   （TEMPORARY 只存在于建它的那个会话里 ⇒ 换个会话补 DROP 是空操作，不报错也不顶用）
--   ⛔ 这里 FLUSH PRIVILEGES 是不需要的（GRANT/REVOKE 自己写 grant 表并生效）；
--      但**手工 UPDATE mysql.* 授权表**的话必须 FLUSH PRIVILEGES —— 本脚本一行手工 UPDATE 都没有。
-- =====================================================================
DROP PROCEDURE IF EXISTS `mall`.`ops_preflight_tmp`;
DROP PROCEDURE IF EXISTS `mall`.`ops_priv_executor_tmp`;
DROP TEMPORARY TABLE IF EXISTS `mall`.`ops_priv_ledger`;
DROP TEMPORARY TABLE IF EXISTS `mall`.`ops_priv_map_tmp`;
SET @sql = NULL;

-- §6 尾：清理之后的复测（🔴 这里才是「在册对象 = 7 过程 + 1 函数」的读数点；§5 那一段跑在 DROP 之前，
--   两处期望值差两枚临时工装，⛔ 拿 §5 的 10 去判 §6 的 8 会把自己绕晕）
SELECT (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'
         AND ROUTINE_TYPE='PROCEDURE') AS procs_in_mall_expected_7,
       (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'
         AND ROUTINE_TYPE='FUNCTION')  AS funcs_in_mall_expected_1,
       (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall') AS total_expected_8,
       (SELECT COUNT(*) FROM mysql.procs_priv WHERE Db='mall'
         AND Routine_name IN ('ops_preflight_tmp','ops_priv_executor_tmp')) AS tmp_grants_expected_0;


