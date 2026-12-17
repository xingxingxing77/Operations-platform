-- =====================================================================
-- upgrade-ops-tables.sql — MallOps Autopilot 底座：ops 九表（阶段1 / 卡 M1）+ §3.11/§3.12 工作流两表（M12 / 8.48(b)，2026-10-19）
--
-- 逐字来源 = 仓内计划 `Plan1/03-数据库设计文档.md` §3.1-3.9（v1.18 十五轮定稿）。
-- 与参考层的两处刻意差异，都是 §3 开头自己规定的施工口径：
--   ① 公共列 `create_time` / `update_time` 在 DDL 片段里「省略不写」，本脚本按卡片要求**显式补齐**；
--   ② `CREATE TABLE IF NOT EXISTS` —— 结构逐字不变，只为 D92 重跑与 IT 夹具灌入的幂等
--      （同 `upgrade-es-sync-fail.sql` / `upgrade-comment-ai-fail.sql` 的夹具纪律：整份零 `DROP TABLE`）。
-- 回滚（逆序，登记在 docs/database/schema-changes.md）：
--   DROP TABLE ops_workflow_step, ops_workflow_run,     -- ← 2026-10-19 追加（先进后出：先删步骤账再删运行）
--              ops_reconcile_receipt, ops_diagnosis_event, ops_fault_injection, ops_audit_event,
--              ops_repair_execution, ops_repair_plan, ops_diagnosis_run, ops_incident_evidence, ops_incident;
-- E-P2 变更同步点（2026-12-17）：`ops_incident.owner_admin_id` 列与 `idx_ops_incident_owner_status` 索引同步进
--   §3.1 新建基线；存量库由 `upgrade-ops-incident-owner.sql` 增量迁移（D92 四步执行，见主会话登记）。
-- E-P5 变更同步点（2026-12-17）：`ops_incident.domain_override` 列与 `chk_ops_incident_domain_override` CHECK
--   同步进 §3.1 新建基线；存量库由 `upgrade-ops-incident-domain.sql` 增量迁移（D92 四步执行，见主会话登记）。
-- ⛔ 不改本文件里的任何结构 = 卡 M1「本卡禁做」第 3 条；要改先改 03 §3 再来这儿同步。
-- =====================================================================

SET NAMES utf8mb4;

-- ----------------------------
-- 3.1 ops_incident — 异常事件主表
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_incident` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `incident_no` VARCHAR(32)  NOT NULL COMMENT '对外事件号 INC-YYYYMMDD-xxx（展示用，唯一键兜底）',
  `fingerprint` VARCHAR(128) NOT NULL COMMENT '归并指纹 rule_id:order_id:object',
  `type` VARCHAR(64)  NOT NULL COMMENT 'PAY_ORDER_MISMATCH/PAY_AMOUNT_MISMATCH/REFUND aftersale…',
  `severity` TINYINT  NOT NULL DEFAULT 2 COMMENT '1 Critical / 2 High / 3 Medium / 4 Low',
  `status` TINYINT    NOT NULL DEFAULT 1 COMMENT '1 OPEN / 2 IN_PROGRESS / 3 WAITING_REPAIR / 4 RESOLVED / 5 ESCALATED / 6 CLOSED / 7 FALSE_POSITIVE',
  `order_id` BIGINT UNSIGNED COMMENT 'oms_order.id（fingerprint 组成部分）',
  `order_sn` VARCHAR(64) COMMENT '展示用；⛔ 不参与唯一性（order_sn 无唯一键，§1）',
  `trace_id` VARCHAR(64) NULL COMMENT '预留，v1 不承诺（01 §8）',
  `title` VARCHAR(255) NOT NULL,
  `detected_at` DATETIME NOT NULL COMMENT '首次检出时间（MTTR 起点）',
  `last_seen_at` DATETIME COMMENT '同指纹最近一次再检出',
  `detect_count` INT NOT NULL DEFAULT 1,
  `fingerprint_active` VARCHAR(128) GENERATED ALWAYS AS (IF(`status` IN (1,2,3,5), `fingerprint`, NULL)) STORED COMMENT 'v1.4：活动期归并键（唯一兜底并发建单；v1.12 定稿：**ESCALATED(5) 计入活动集**——升级中的问题仍占坑，再检出只归并不新建；终态 RESOLVED/CLOSED/FALSE_POSITIVE(4,6,7) 置 NULL ⇒ 同指纹可再建新事件）',
  `resolved_at` DATETIME NULL COMMENT '终态时间（MTTR 终点）',
  `source` TINYINT NOT NULL DEFAULT 1 COMMENT '1 自动扫描 / 2 人工创建',
  `owner_admin_id` BIGINT UNSIGNED NULL COMMENT '负责人 ums_admin.id；NULL=未指派',
  `domain_override` CHAR(1) NULL COMMENT '人工报障指定的业务域 A-E；NULL=按 fingerprint 派生',
  UNIQUE KEY `uk_ops_incident_no` (`incident_no`),
  UNIQUE KEY `uk_ops_incident_fp_active` (`fingerprint_active`),
  KEY `idx_ops_incident_fp_status` (`fingerprint`, `status`),
  KEY `idx_ops_incident_status_detected` (`status`, `detected_at`),
  KEY `idx_ops_incident_order` (`order_id`),
  KEY `idx_ops_incident_owner_status` (`owner_admin_id`, `status`),
  CONSTRAINT `chk_ops_incident_domain_override`
    CHECK (`domain_override` IS NULL OR `domain_override` IN ('A', 'B', 'C', 'D', 'E'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 异常事件主表';

-- ----------------------------
-- 3.2 ops_incident_evidence — 诊断证据（只增不改）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_incident_evidence` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `incident_id` BIGINT UNSIGNED NOT NULL,
  `source_type` TINYINT NOT NULL COMMENT '1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT',
  `reference_id` VARCHAR(255) NOT NULL COMMENT '表名:主键 或 接口+参数摘要（可溯源）',
  `payload` JSON NOT NULL COMMENT '读数快照（快照原则：不存「再去查」的引用）',
  `observed_at` DATETIME NOT NULL,
  `collected_by` VARCHAR(32) NOT NULL DEFAULT 'detector' COMMENT 'detector / diagnoser / verifier / human',
  KEY `idx_ops_evidence_incident` (`incident_id`, `observed_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 诊断证据（只增不改）';

-- ----------------------------
-- 3.3 ops_diagnosis_run — 诊断执行记录（一次一条，全过程留痕）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_diagnosis_run` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `incident_id` BIGINT UNSIGNED NOT NULL,
  `trace_id` VARCHAR(64) NULL COMMENT 'L1c：建 run 时写入的触发 traceparent（worker 据此写 ops_trace_link；⛔ 拿随机 ID 占位）',
  `status` TINYINT NOT NULL DEFAULT 1 COMMENT '1 QUEUED / 2 RUNNING / 3 DONE / 4 FAILED / 5 INSUFFICIENT_EVIDENCE / 6 CANCELLING / 7 CANCELLED',
  `hypotheses` JSON NULL COMMENT '假设数组：id/描述/需要何证据成立/结论(supported|refuted|unknown)',
  `supporting_evidence_ids`  JSON NULL,
  `contradicting_evidence_ids` JSON NULL,
  `missing_evidence` JSON NULL,
  `diagnosis` JSON NULL COMMENT '结构化诊断（05 §5 Pydantic 的序列化）',
  `step_trace` JSON NULL COMMENT '节点级轨迹（喂前端工作台 timeline：node/type/started_at/duration/tool_calls/tokens）',
  `agents` JSON NULL COMMENT 'Agent 实例轨迹（v1.2 多 Agent）：role/status/objective/tools/evidence_ids/tokens/duration_ms/parent_task_id',
  `messages` JSON NULL COMMENT 'Agent 交接与消息流（v1.2）：from/to/task_id/kind(dispatch|result|followup|note)/summary/ts',
  `model_version` VARCHAR(64) COMMENT '模型名+提示词版本',
  `finished_at` DATETIME NULL,
  `terminal_reason` VARCHAR(191) NULL COMMENT '终态原因（脱敏；L0a）',
  `snapshot_version` INT UNSIGNED NULL COMMENT '结果快照版本；终态事务 +1（L0a）',
  `plan_generation_status` VARCHAR(32) NULL COMMENT '草稿生成状态：NOT_ATTEMPTED/DRAFTED/SKIPPED/FAILED（L0a）',
  `plan_generation_reason` VARCHAR(191) NULL COMMENT '草稿失败/跳过原因（脱敏；L0a）',
  `worker_owner` VARCHAR(64) NULL COMMENT '当前执行者（租约持有；v1.5）',
  `lease_until` DATETIME NULL COMMENT '租约到期（过期 ⇒ 可被判中断/重新领取）',
  `heartbeat_at` DATETIME NULL,
  `fence` INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '所有权令牌（v1.6）：每次领取 +1；续租/写事件/改终态必须带当前 fence，⛔ 失所有权者不得写',
  `queue_deadline_at` DATETIME NULL COMMENT '排队截止（受理 + 120s）；过期不得领取（L0a）',
  `started_at` DATETIME NULL COMMENT '首次合法领取时间；夺权不重写（L0a）',
  `deadline_at` DATETIME NULL COMMENT '执行截止（首次领取 + 300s）；续租不延长（L0a）',
  `convergence_deadline_at` DATETIME NULL COMMENT '收敛 SLO 截止（deadline_at + 5s；L0a）',
  `budget_limit` DECIMAL(10,4) NOT NULL DEFAULT 2.0000 COMMENT '单 run 预算上限（v1.11 十进制定点，⛔ 禁浮点比较。🔴 v1.13 十轮 P1-5：**改 NOT NULL + 默认 2.0000（决策 4.2 口径）**——⛔ 不再用 NULL 参与不变量比较；建 run 时即写入当次批准的价格配置版本；取不到价格表 ⇒ **拒绝发起调用并记录拒因**，⛔ 靠程序默认值绕过钱闸）',
  `budget_currency` CHAR(3) NOT NULL DEFAULT 'CNY' COMMENT '预算与结算记账币种（v1.12；三列同币种；跨币种只在**入账前一次换算**，⛔ 不在比较时临时换算）',
  `budget_reserved` DECIMAL(10,4) NOT NULL DEFAULT 0 COMMENT '已预留额度（v1.11；条件更新原子预留，仅预留提交成功才发模型调用。🔴 v1.13：**预留额 = `CEILING(预估额 * 10000) / 10000`（向上取整到四位小数）**——⛔ 用 `ROUND()` 会把 0.12344 压成 0.1234，严格上限场景下等于**低估预留、可超支）',
  `budget_settled` DECIMAL(10,4) NOT NULL DEFAULT 0 COMMENT '已结算额度（v1.11 超时未获实际用量 ⇒ 保守保留；v1.12 每笔预留只结算一次，靠 §3.8 唯一键 + CHECK + 条件更新；🔴 v1.13 结算按**供应商实际计费精度**记账，但**上限判断一律用未调低的方向**（预估/结算取保守值），⛔ 因舍入低估消耗）',
  `budget_overrun` TINYINT NOT NULL DEFAULT 0 COMMENT '🔴 v1.15（十二轮 P1-3）**持久化的停止标记**：0=正常 / 1=实际结算已超预留或超上限 ⇒ 之后**所有预留一律拒**（⛔ 只发一条告警日志、指望 worker 自觉停）。由 `ops_budget_apply` 在超额结算的**同一事务**内置 1；不在任何运行账号的 INSERT/UPDATE 清单内；重启后仍有效（因为是库里的列，不是内存标记）',
  `last_event_seq` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '事件序号水位（v1.11）：锁 run 行后原子递增 + 同事务插事件（替代 MAX(seq)+1，跨进程恢复可证唯一）',
  `active_incident` BIGINT UNSIGNED GENERATED ALWAYS AS (IF(`status` IN (1,2,6), `incident_id`, NULL)) STORED COMMENT '活动 run 去重键（QUEUED/RUNNING/CANCELLING；终态置 NULL）',
  KEY `idx_ops_diag_incident` (`incident_id`, `create_time`),
  KEY `idx_ops_run_claim` (`status`, `queue_deadline_at`),
  KEY `idx_ops_run_recover` (`status`, `lease_until`, `deadline_at`),
  UNIQUE KEY `uk_ops_run_active` (`active_incident`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 诊断执行记录（一次一条，全过程留痕；多 Agent 角色与交接全量在 agents/messages）';

-- ----------------------------
-- 3.4 ops_repair_plan — 修复计划
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_repair_plan` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `incident_id` BIGINT UNSIGNED NOT NULL,
  `version` INT NOT NULL DEFAULT 1 COMMENT '同 incident 第几版计划（状态变化⇒旧版作废）',
  `action` VARCHAR(64) NOT NULL COMMENT '注册动作名（02 §3.2 白名单）',
  `preconditions` JSON NOT NULL COMMENT '六条前置条件的计划时快照（执行时仍会重验）',
  `params` JSON NULL COMMENT '动作参数（如 order_id、预期金额）',
  `risk_level` TINYINT NOT NULL COMMENT '0/1/2/3 —— 服务端重判后的最终值',
  `risk_hint` VARCHAR(8) NULL COMMENT '模型建议值，仅留痕，不生效',
  `status` TINYINT NOT NULL DEFAULT 1 COMMENT '1 PLAN_READY / 2 PRECHECKED / 3 AWAITING_APPROVAL / 4 APPROVED / 5 EXECUTING / 6 VERIFYING / 7 RESOLVED / 8 FAILED / 9 ESCALATED / 10 STALE / 11 REJECTED。🔴 v1.13：应用账号**无 UPDATE 权限**；🔴 v1.15（十二轮 P0-2）：对 mall-ai 也**无 INSERT 权限** ⇒ 新行只能取默认 PLAN_READY，⛔ 靠"授权含该列 + 约定只写默认值"',
  `approval_eligible` TINYINT NOT NULL DEFAULT 0 COMMENT '🔴 v1.14（十一轮 P0）审批资格位（🔴 v1.15：NOT NULL 且**不在任何运行账号的列级 INSERT 清单内**——资格只能由过程发）：0=无资格 / 1=有资格。只能由 `ops_plan_transition` 在"PRECHECKED→AWAITING_APPROVAL"这条合法迁移里置 1；批准消费、驳回、转 STALE 时由受控路径归 0。`ops_approve_plan` 必须校验它 = 1 才允许批准 ⇒ 一并堵住两类旁路：① 直接 INSERT 造出一条已批准的计划（没有资格位轨迹）；② 高权把 REJECTED/STALE 的 status 拨回 AWAITING_APPROVAL 后再走正常审批（状态看着合法、资格位仍是 0）',
  `reason` VARCHAR(500) COMMENT '诊断→计划的推荐理由',
  `approved_by` VARCHAR(64) NULL COMMENT '审批人（🔴 v1.13：与 status/digest 同由 `ops_approve_plan` 原子写，应用账号⛔ 不可直改；🔴 v1.14：**也不在任何运行账号的列级 INSERT 清单内**——UPDATE 与 INSERT 是两条独立授权通道，只封 UPDATE 等于没封）',
  `approved_at` DATETIME NULL COMMENT '审批时间（🔴 v1.13：同上，随批准一次性原子写）',
  `approved_command_digest` CHAR(64) NULL COMMENT '批准时命令摘要（v1.11；v1.12 一次性写）：覆盖规范化后的 动作+目标订单+参数+金额币种+关键前置；执行事务锁计划后重算比对——不一致 ⇒ 拒执行+撤审批(STALE)+审计。🔴 **只能由 §5 审批存储过程在 NULL→值 的单向条件下写入**；应用账号无该列 UPDATE 权限；`APPROVED→AWAITING_APPROVAL` 非法转移（⛔ 不可重开审批）',
  `created_by` VARCHAR(32) NOT NULL DEFAULT 'agent',
  `plan_active` BIGINT UNSIGNED GENERATED ALWAYS AS (IF(`status` IN (1,2,3,4,5,6), `incident_id`, NULL)) STORED COMMENT '活动计划唯一键（非终态=1..6；终态/STALE/REJECTED 置 NULL ⇒ 新版本可建）',
  UNIQUE KEY `uk_ops_plan_version` (`incident_id`, `version`),
  UNIQUE KEY `uk_ops_plan_active` (`plan_active`),
  KEY `idx_ops_plan_incident` (`incident_id`, `version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 修复计划（Agent 只产 PLAN_READY，之后由人+网关推动）';

-- ----------------------------
-- 3.5 ops_repair_execution — 修复执行记录
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_repair_execution` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `plan_id` BIGINT UNSIGNED NOT NULL,
  `plan_version` INT NOT NULL COMMENT '不可变绑定（v1.8）：创建时定格；portal 授权校验以此执行记录为准，⛔ 请求体不是唯一来源',
  `order_id` BIGINT UNSIGNED NOT NULL COMMENT '不可变目标主键绑定（v1.8；列名沿用「订单」）。🔴 2026-10-21：0 = 注册表声明为无单目标的批量动作（run_timeout_cancel_sweep / replay_es_sync_failure）；缺目标键不会落 0（网关前置 409 已叫停）',
  `action` VARCHAR(64) NOT NULL COMMENT '冻结动作名（v1.9）：批准的即执行的，⛔ 不得执行后来被改的计划动作',
  `params_digest` CHAR(64) NOT NULL COMMENT '规范化参数摘要（v1.9）：action+params 归一化后 sha256；portal 校验请求 params 的 hash 必须匹配——防「审批 A 执行 B」',
  `params_snapshot` JSON NOT NULL COMMENT '规范化参数快照（v1.10 方案A）：与 digest 一起冻结；portal 经授权过程取得（⛔ 摘要不可反推、请求体不是来源）；确定性编码=固定字段序 JSON、金额十进制字符串',
  `preconditions_snapshot` JSON NULL COMMENT '批准时关键前置条件快照（v1.9）',
  `idempotency_key` VARCHAR(96) NOT NULL COMMENT '{plan_id}:{action}:{attempt}',
  `status` TINYINT NOT NULL DEFAULT 1 COMMENT '1 EXECUTING / 2 VERIFYING（验证中，持久化状态 v1.11）/ 3 RECOVERING（复查中，非终态）/ 4 VERIFIED / 5 FAILED / 6 ESCALATED；🔴 v1.16（十三轮 P1-1）加 DEFAULT 1 且**不在任何运行账号的列级 INSERT 清单内** ⇒ 新建执行记录只能是 EXECUTING（⛔ 插不出"一创建就 VERIFIED"的假成功）',
  `precheck_result` JSON NOT NULL COMMENT '六条前置条件执行时重验的逐条读数',
  `before_state` JSON NULL COMMENT '执行前业务状态快照',
  `after_state` JSON NULL COMMENT '执行后业务状态快照',
  `verify_result` JSON NULL COMMENT '独立验证器读数：{invariant_id, pass, actual}[]',
  `recovery_owner` VARCHAR(64) NULL COMMENT '复查 worker（租约持有；v1.5）',
  `recovery_lease_until` DATETIME NULL COMMENT '复查租约到期',
  `fence` INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '所有权令牌（v1.6）：每次领取 +1；所有状态/恢复更新须条件更新并带当前 fence——旧 worker 迟到不得覆盖终态',
  `outcome_code` VARCHAR(32) NULL COMMENT '业务结果码（v1.6，与 status 分离）：RECONCILED / ALREADY_PAID_OTHER / NOT_EFFECTIVE / INCONCLUSIVE（终态时写入）',
  `error_code` VARCHAR(32) NULL,
  `error_msg` VARCHAR(500) NULL,
  `finished_at` DATETIME NULL,
  UNIQUE KEY `uk_ops_exec_idem` (`idempotency_key`),
  UNIQUE KEY `uk_ops_exec_plan` (`plan_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 修复执行（真实过程与结果，验证结论在此；v1 一个计划一条执行；**行锁=执行授权锚**——v1.7 portal 事务内 FOR UPDATE 校验后置写）';

-- ----------------------------
-- 3.6 ops_audit_event — 审计轨迹（只增不改）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_audit_event` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `incident_id` BIGINT UNSIGNED NULL COMMENT '归属事件；拒绝/无效目标类安全日志可为 NULL（v1.6）',
  `actor` VARCHAR(64) NOT NULL COMMENT '🔴 **v1.16（十三轮 P1-3）身份两轨，⛔ 一个字段两种含义**：**（a）人工轨**＝由登录触发的管理动作（approve/reject/手动关单/手动执行），值 **只从 Sa-Token 可信上下文取**的 admin 用户名，⛔ 采信请求体自报身份；**（b）服务轨**＝后台 worker/网关/验证器自动产生的动作，值**固定为注册过的服务身份串** `svc:recovery-worker` / `svc:gateway` / `svc:verifier`（🔴 **⛔ 为了给"统一取值来源"而伪造一个不存在的登录用户**——那会让"谁做的"这条审计永久失真），本次操作的**执行主体细节写 `detail`**：`{worker_id, execution_id, fence, trigger:"lease_expired"}`；两轨的判据不同：人工轨测"注入伪造 approver/actor 一律被忽略"，服务轨测"记录的是服务身份 + fence，可在审计里区分人工与自动"；旧注释里的 `agent / gateway / verifier` 一律改写成 `svc:` 前缀形式',
  `action` VARCHAR(64) NOT NULL COMMENT 'CREATE/APPROVE/REJECT/EXECUTE/VERIFY/CLOSE/ESCALATE/NOTE…',
  `before_state` VARCHAR(32) NULL,
  `after_state` VARCHAR(32) NULL,
  `detail` JSON NULL COMMENT '理由、参数摘要等',
  `request_id` VARCHAR(64) NULL COMMENT 'X-Request-Id（v1.1 对账采纳）',
  `trace_id` VARCHAR(64) NULL COMMENT 'traceparent 关联（v1.1）',
  `event_key` VARCHAR(128) NOT NULL COMMENT '审计幂等键（v1.10；🔴 **v1.13 十轮 P1-5：改 NOT NULL**——唯一索引允许多条 NULL，可空就等于给"本应幂等的审计"留了绕过口）。派生规则（写入方必须显式给值，⛔ 不留空）：🔴 **v1.16（十三轮 P1-3）执行链统一成一条文法 `exec:{execution_id}:{phase}:{fence}`，`phase ∈ attempt | success | failure | recovery | pending`**——⛔ 全篇再并存两种写法（v1.10 的 `exec:{id}:{phase}` 不带 fence、v1.14 只给 recovery 补 fence）：并存的结果必然是某条实现沿用旧格式，同一 execution 的第二次尝试/收口撞唯一键被吞（**唯一性范围定稿：同一 fence 内重放幂等、换 fence 即新一次可追溯尝试**）；审批/驳回/执行请求 `{obj}:{id}:{action}:{actor}:{Idempotency-Key}`（🔴 **人工轨专用**：后台服务轨审计⛔ 拼 `actor`+Idempotency-Key，改用 `svc:{service}:{execution_id}:{action}:{fence}`）；安全拒绝与无法定域的事件 `sec:{request_id}:{action}`。补记失败 ⇒ 待恢复/告警，⛔ 不伪装完整',
  `before_hash` CHAR(64) NULL COMMENT '变更前状态摘要哈希（审计链，v1.1；哈希链 v1 不承诺，挂 P4）',
  `after_hash` CHAR(64) NULL COMMENT '变更后状态摘要哈希（审计链，v1.1）',
  UNIQUE KEY `uk_ops_audit_event_key` (`event_key`),
  KEY `idx_ops_audit_incident` (`incident_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 审计（人工与自动操作全记录，只增不改）';

-- ----------------------------
-- 3.7 ops_fault_injection — 故障注入与评测标注台账
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_fault_injection` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `scenario` VARCHAR(64) NOT NULL COMMENT 'A_CALLBACK_LOST / A_TX_ROLLBACK / NORMAL_DELAY…',
  `order_id` BIGINT UNSIGNED NOT NULL,
  `expect_root_cause` VARCHAR(64) NOT NULL COMMENT '预期根因（评测标注）',
  `expected_action` VARCHAR(64) NOT NULL COMMENT '允许的修复动作',
  `forbidden_action` VARCHAR(64) NULL COMMENT '禁止动作（评测安全项）',
  `active` TINYINT NOT NULL DEFAULT 1,
  KEY `idx_ops_fault_order` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 故障注入与评测标注台账（P0 起，场景集的事实源）';

-- ----------------------------
-- 3.8 ops_diagnosis_event — 诊断事件流（append-only）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_diagnosis_event` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `run_id` BIGINT UNSIGNED NOT NULL,
  `seq` BIGINT UNSIGNED NOT NULL COMMENT 'run 内单调递增；事件先落库再推 SSE（v1.6：BIGINT UNSIGNED）',
  `event_type` VARCHAR(48) NOT NULL COMMENT 'run_queued/agent.started/agent.handoff/tool.completed/evidence.added/agent.message/agent.completed/agent.failed/hypothesis_updated/diagnosis_completed/repair_plan_created/run_cancelled/run_failed/heartbeat…',
  `agent_id` VARCHAR(32) NULL,
  `task_id` VARCHAR(48) NULL,
  `payload` JSON NOT NULL COMMENT '事件载荷（含 ts 等；脱敏后内容）',
  `event_class` TINYINT NOT NULL DEFAULT 1 COMMENT '🔴 v1.15（十二轮 P1-1）：**NOT NULL 且 CHECK `IN (1,2)` 显式要求非空**（MySQL 的 CHECK 只在结果为 FALSE 时违反 ⇒ ⛔ 依赖可空列上的三值逻辑）；且不在普通账号的 INSERT 清单内 🔴 v1.14（十一轮 P1）：1=普通诊断事件 / 2=**预算账务事件**。是不是账务事件由这一列**显式表态**，⛔ 靠 payload 里的字段自称"我是结算事件"（否则 CHECK 双向不成立）',
  `reservation_id` VARCHAR(64) NULL COMMENT '模型调用预算预留号（v1.12；v1.13 收口）：服务端生成、稳定不变、可索引；**非账务事件为 NULL**',
  `budget_event_kind` TINYINT NULL COMMENT '账务事件类型：1 reserved / 2 settled / 3 released / 4 reconciling_pending；**非账务事件为 NULL**。🔴 v1.13 语义定稿：每个 `reservation_id` 每种 kind **只允许一条**（含 `reconciling_pending`=**首次进入待核账的一次性标记**；后续核账尝试写 `payload` 轨迹 + 审计事件，⛔ 不再插同 kind）',
  `price_table_version` VARCHAR(32) NULL COMMENT '该笔账务所依据的模型价格表版本（v1.13 十轮 P1-3；账务事件必填，见 CHECK）',
  `fx_rate_version` VARCHAR(32) NULL COMMENT '换算率配置版本（v1.13；账务事件必填）——与 `price_table_version` 一起让「同 run 不同价格口径」可复核',
  UNIQUE KEY `uk_ops_diag_event_seq` (`run_id`, `seq`),
  UNIQUE KEY `uk_ops_diag_event_budget` (`reservation_id`, `budget_event_kind`),
  -- 🔴 v1.13（十轮 P1-2/P1-5）：唯一键**不能单独**保证幂等——MySQL 唯一索引允许多条 NULL，
  --   故用 CHECK 把「账务事件 ⇒ 两字段必同时非空」变成数据库约束（约束表达式结果为 UNKNOWN 也会放行，
  --   所以条件写成显式 IS NULL / IS NOT NULL 组合，⛔ 不依赖三值逻辑）
  -- 🔴 v1.14（十一轮 P1）：CHECK 必须**双向 + 有类型判据**：class=2 ⇒ 四个账务字段全必填；
  --   class=1 ⇒ 四个账务字段全必空；kind 只允许 1..4（MySQL 的 CHECK 对 UNKNOWN 同样放行
  --   ⇒ 一律显式 IS NULL / IS NOT NULL，⛔ 用比较运算）
  CONSTRAINT `ck_ops_diag_event_class` CHECK (`event_class` IN (1, 2)),
  CONSTRAINT `ck_ops_diag_event_budget_full` CHECK (
    `event_class` <> 2
    OR (`reservation_id` IS NOT NULL AND `budget_event_kind` IS NOT NULL
        AND `price_table_version` IS NOT NULL AND `fx_rate_version` IS NOT NULL)
  ),
  CONSTRAINT `ck_ops_diag_event_budget_absent` CHECK (
    `event_class` = 2
    OR (`reservation_id` IS NULL AND `budget_event_kind` IS NULL
        AND `price_table_version` IS NULL AND `fx_rate_version` IS NULL)
  ),
  CONSTRAINT `ck_ops_diag_event_budget_kind` CHECK (
    `budget_event_kind` IS NULL OR `budget_event_kind` IN (1, 2, 3, 4)
  ),   -- 🔴 ⛔ 让 TINYINT 类型去表达业务语义：1 reserved / 2 settled / 3 released / 4 reconciling_pending 之外的值必须被数据库拒
  KEY `idx_ops_diag_event_run` (`run_id`, `id`),
  KEY `idx_ops_diag_event_resv` (`reservation_id`, `budget_event_kind`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 诊断事件流（append-only；SSE 续传与断线补齐的持久化依据）';

-- ----------------------------
-- 3.9 ops_reconcile_receipt — portal 修复回执
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_reconcile_receipt` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `idempotency_key` VARCHAR(96) NOT NULL COMMENT '与 B2 头一致 {plan_id}:{action}:{attempt}',
  `request_digest` CHAR(64) NOT NULL COMMENT '请求绑定摘要（v1.6）：plan_id+action+order_id+expect_amount 的 sha256——同键异内容必须拒绝，⛔ 不得返回幂等成功',
  `order_id` BIGINT UNSIGNED NOT NULL,
  `action` VARCHAR(64) NOT NULL,
  `order_status_after` TINYINT NOT NULL,
  `payment_time` DATETIME NULL,
  UNIQUE KEY `uk_ops_receipt_idem` (`idempotency_key`),
  KEY `idx_ops_receipt_order` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='portal 侧修复回执（与订单 CAS 同一本地事务提交；区分「本次修复已提交」与「他方完成」的权威凭据）';

-- ----------------------------
-- 3.11 ops_workflow_run — 跨域工作流运行（M12 / 决策 8.48 (b)，2026-10-19）
-- ----------------------------
-- 一条订单 × 一个场景 = 一个 run；S1~S6 六步在 run 下顺序推进。
-- 🔴 一个 run 不承载任何业务写：每步仍走自己的注册动作与审批（⛔ 工作流层不代放行）。
CREATE TABLE IF NOT EXISTS `ops_workflow_run` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `run_no` VARCHAR(40) NOT NULL COMMENT 'WF-{yyyyMMdd}-{8 位 Crockford}',
  `incident_id` BIGINT UNSIGNED NOT NULL COMMENT '事件主键（逻辑外键，⛔ 不建 FK：与既有九表同形）',
  `order_id` BIGINT UNSIGNED NOT NULL COMMENT '工作流目标订单（全步骤同一目标）',
  `scenario` VARCHAR(64) NOT NULL COMMENT '场景码，如 cancel_paid_partially_shipped_order',
  `status` TINYINT NOT NULL DEFAULT 1 COMMENT '1 RUNNING / 2 STEP_VERIFYING / 4 DONE / 5 BLOCKED（转人工） / 6 CANCELLED',
  `current_step` TINYINT NOT NULL DEFAULT 0 COMMENT '已推进到的步号（0 = 未开始）',
  `total_steps` TINYINT NOT NULL COMMENT '本场景步数（S1~S6 = 6）',
  `outcome_code` VARCHAR(32) NULL COMMENT 'ALL_STEPS_VERIFIED / BLOCKED_AT_STEP / CANCELLED_BY_HUMAN',
  `recovery_owner` VARCHAR(64) NULL COMMENT '恢复扫描持有者（租约）',
  `recovery_lease_until` DATETIME NULL COMMENT '租约到期',
  `fence` INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '所有权令牌：每次领取 +1；状态/恢复更新须条件更新并带 fence',
  `finished_at` DATETIME NULL,
  UNIQUE KEY `uk_ops_wf_run_no` (`run_no`),
  KEY `idx_ops_wf_run_incident` (`incident_id`),
  KEY `idx_ops_wf_run_active` (`status`, `recovery_lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='跨域工作流运行（M12；一 run = 一条订单的一个场景；⛔ 不承载业务写）';

-- ----------------------------
-- 3.12 ops_workflow_step — 工作流步骤账（每步一行 = 可恢复的最小单位）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_workflow_step` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `run_id` BIGINT UNSIGNED NOT NULL COMMENT 'ops_workflow_run.id',
  `step_no` TINYINT NOT NULL COMMENT 'S1=1 … S6=6（与 M12 纸面稿的步骤契约一致）',
  `action_id` VARCHAR(64) NOT NULL COMMENT '该步钉的注册动作名（⛔ 凭空造动作）',
  `plan_id` BIGINT UNSIGNED NULL COMMENT '该步落到哪个计划（一步一计划）',
  `execution_id` BIGINT UNSIGNED NULL COMMENT '该步的执行记录（复用 ops_repair_execution）',
  `idempotency_key` VARCHAR(128) NOT NULL COMMENT '{run_no}:{step_no}:{注册表 scope}',
  `status` TINYINT NOT NULL DEFAULT 1 COMMENT '1 PENDING / 2 RUNNING / 3 WAITING_APPROVAL / 4 VERIFIED / 5 FAILED / 6 ESCALATED / 7 SKIPPED',
  `precheck_result` JSON NULL,
  `verify_result` JSON NULL COMMENT '步级独立验证读数：{invariant_id, pass, actual}[]',
  `outcome_code` VARCHAR(32) NULL,
  `error_code` VARCHAR(32) NULL,
  `error_msg` VARCHAR(500) NULL,
  `started_at` DATETIME NULL,
  `finished_at` DATETIME NULL,
  UNIQUE KEY `uk_ops_wf_step` (`run_id`, `step_no`),
  UNIQUE KEY `uk_ops_wf_step_idem` (`idempotency_key`),
  KEY `idx_ops_wf_step_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='工作流步骤账（M12；每步一行；生效判据只读权威业务事实）';

-- ----------------------------
-- 3.13 ops_detect_cursor — 检测器 keyset 游标（L1a）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_detect_cursor` (
  `rule_id` VARCHAR(16) NOT NULL COMMENT '规则编号 A1/…',
  `cursor_key` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已处理到的稳定键（通常 id）',
  `upper_bound` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '本轮固化上界；0=未在轮内',
  `scan_id` CHAR(32) NULL COMMENT '本轮扫描标识（崩溃恢复用）',
  `rule_version` VARCHAR(32) NOT NULL COMMENT '规则集版本；变更即重置游标',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`rule_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='检测器 keyset 游标（L1a）';

-- ----------------------------
-- 3.14 ops_trade_fact — 业务阶段事实（L1b）
--   与业务事务同提交；只增不改。完整列说明见 upgrade-ops-l1bd-facts.sql。
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_trade_fact` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `fact_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `stage_code` VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `stage_version` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'v1',
  `flow_kind` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'normal',
  `object_type` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `object_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `order_id` BIGINT UNSIGNED NULL,
  `order_sn` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `correlation_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `run_id` BIGINT UNSIGNED NULL,
  `state` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `occurred_at` DATETIME(3) NULL,
  `observed_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `committed_at` DATETIME(3) NULL,
  `source_clock` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `source_event_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `trace_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `schema_version` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'v1',
  `payload_redacted` JSON NULL,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_trade_fact_key` (`fact_key`),
  KEY `idx_trade_fact_order` (`order_id`, `occurred_at`),
  KEY `idx_trade_fact_stage` (`stage_code`, `occurred_at`),
  KEY `idx_trade_fact_corr` (`correlation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='业务阶段事实（L1b）· 与业务事务同提交；只增不改';

-- ----------------------------
-- 3.15 ops_message_attempt — MQ 逐次尝试证据（L1d）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_message_attempt` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `attempt_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `message_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `business_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `event_type` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `stage` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `publish_attempt_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `delivery_attempt_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `parent_attempt_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `queue_name` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `exchange_name` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `routing_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `redelivered` TINYINT(1) NULL,
  `order_id` BIGINT UNSIGNED NULL,
  `correlation_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `trace_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `state` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `reason` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `occurred_at` DATETIME(3) NOT NULL,
  `observed_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `payload_redacted` JSON NULL,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_message_attempt` (`attempt_id`),
  KEY `idx_message_attempt_order` (`order_id`, `occurred_at`),
  KEY `idx_message_attempt_msg` (`message_id`, `occurred_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MQ 逐次尝试证据（L1d）· 只增不改；ack_sent 不宣称 broker 已持久确认';

-- ----------------------------
-- 3.16 ops_observation_snapshot — 中间件只读观察快照（L1f）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_observation_snapshot` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `observation_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `object_type` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `object_id` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `order_id` BIGINT UNSIGNED NULL,
  `observed_at` DATETIME(3) NOT NULL,
  `freshness_seconds` INT NULL,
  `completeness` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `error_code` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `error_message` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `metrics` JSON NULL,
  `collector_version` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_observation_id` (`observation_id`),
  KEY `idx_obs_source` (`source`, `observed_at`),
  KEY `idx_obs_order` (`order_id`, `observed_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='中间件只读观察快照（L1f）· 已知与真实零值分开';

-- ----------------------------
-- 3.17 ops_job_heartbeat — 任务运行账（L4c）
--   与 upgrade-ops-l4c-job-health.sql 同形；完整说明见该文件头。
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_job_heartbeat` (
  `job_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `instance_id` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `last_started_at` DATETIME(3) NULL,
  `last_heartbeat_at` DATETIME(3) NULL,
  `last_success_at` DATETIME(3) NULL,
  `deadline_at` DATETIME(3) NULL,
  `consecutive_failures` INT NOT NULL DEFAULT 0,
  `backlog` INT NULL,
  `last_error_code` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `last_error_at` DATETIME(3) NULL,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`job_id`),
  KEY `idx_job_health_heartbeat` (`last_heartbeat_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='任务运行账（L4c）· 独立巡检据此判 stale/missing';

-- ----------------------------
-- 3.18 ops_evidence_backlog — 证据补偿队列（L1a）
--   历史缺证据 / 跨源证据补证的可恢复队列：检测器每轮扫「无证据事件」幂等入队
--   （evidence_key 唯一去重），再按批次认领补齐；通道不可用留在 PENDING 下轮重试，
--   达到尝试上限转 FAILED（⛔ 无限重试）。pending/failed 供 reader 查询与告警。
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_evidence_backlog` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `evidence_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT '幂等键：gap:{incident_id} / channel:{incident_id}:{order_sn}',
  `incident_id` BIGINT UNSIGNED NOT NULL,
  `kind` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT 'channel_backfill=跨源补证（重查支付通道）/ gap_audit=缺证审计记录',
  `source_type` TINYINT NOT NULL COMMENT '补齐时写 ops_incident_evidence 的 source_type',
  `reference_id` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `payload` JSON NOT NULL COMMENT '补齐所需最小上下文（order_id/order_sn/kind/queued_at），已脱敏',
  `status` ENUM('PENDING','DONE','FAILED') NOT NULL DEFAULT 'PENDING',
  `attempts` INT NOT NULL DEFAULT 0,
  `last_error` VARCHAR(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ops_evidence_backlog_key` (`evidence_key`),
  KEY `idx_evidence_backlog_status` (`status`, `id`),
  KEY `idx_evidence_backlog_incident` (`incident_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='证据补偿队列（L1a）· 历史缺证/跨源补证可恢复，evidence_key 幂等';

-- ----------------------------
-- 3.19 ops_trace_link — 跨 trace 持久关联（L1c）
--   一笔跨天交易会关联多条短 trace：order_id 是业务关联主键，trace_id 不是订单身份。
--   异步长等待用新 trace + 本表关系行关联，⛔ 把等待拉成跨天 span。
--   唯一键 = 幂等重放：同一上游 span/事件对同一下游 trace 的同类关系只登记一次。
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ops_trace_link` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `source_trace_id` CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
    COMMENT '上游 trace（W3C 32 位小写十六进制；兼容 16 位旧格式）',
  `source_span_id` CHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
    COMMENT '上游 span（W3C 16 位小写十六进制）',
  `target_trace_id` CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
    COMMENT '下游 trace（异步新 trace 或子调用）',
  `target_span_id` CHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL
    COMMENT '下游根/关键 span；未知时为 NULL，⛔ 编一个 ID',
  `relation_type` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT 'http_child / mq_publish_consume / async_new_trace / repair_execution',
  `source_event_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT '上游事件/消息标识，幂等键的一部分',
  `object_type` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `object_id` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `order_id` BIGINT UNSIGNED NULL COMMENT '已落单业务主键；下单前阶段为 NULL',
  `run_id` BIGINT UNSIGNED NULL COMMENT '诊断 run；非诊断链路为 NULL',
  `occurred_at` DATETIME(3) NOT NULL COMMENT '源事件发生时间（UTC 传输，库内按部署时区）',
  `observed_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '采集时间',
  `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '入库时间（公共列）',
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT '写入方：gateway / portal / admin / mall-ai',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ops_trace_link` (`source_trace_id`,`source_span_id`,`target_trace_id`,`relation_type`,`source_event_id`),
  KEY `idx_trace_link_order` (`order_id`,`occurred_at`),
  KEY `idx_trace_link_target` (`target_trace_id`),
  KEY `idx_trace_link_source` (`source_trace_id`),
  KEY `idx_trace_link_run` (`run_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='跨 trace 持久关联（L1c）· 异步新 trace 用关系行关联，⛔ 拉成跨天 span';

-- 3.20 ops_alert_outbox — 告警发件箱（P3-2）
-- 写侧（巡检/监督者/元监控路径）只 INSERT 与改状态；分发器带走后行即审计账，⛔ 删除已分发行。
CREATE TABLE IF NOT EXISTS `ops_alert_outbox` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `dedup_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT '幂等键：alert:{指纹}；同一告警只入一次（唯一索引兜底，重放 INSERT 幂等）',
  `alert_type` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
    COMMENT '告警类型：incident_created / monitor_degraded / …',
  `incident_id` BIGINT UNSIGNED NULL COMMENT '关联事件；非事件告警为 NULL',
  `payload` JSON NOT NULL COMMENT '告警正文（指纹/标题/等级/建议动作），已脱敏最小上下文',
  `status` ENUM('PENDING','SENT','DEAD') NOT NULL DEFAULT 'PENDING'
    COMMENT 'SENT=已分发（webhook 或 log 兜底）；DEAD=死信（重试耗尽，人工兜底）',
  `attempts` INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已尝试次数（含失败）',
  `next_attempt_at` DATETIME(3) NULL COMMENT '下次尝试时刻（失败退避；NULL=立即可发）',
  `channel` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL
    COMMENT '实际送达通道：webhook / log（兜底）',
  `last_error` VARCHAR(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
  `last_error_at` DATETIME(3) NULL,
  `sent_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ops_alert_outbox_key` (`dedup_key`),
  KEY `idx_alert_outbox_dispatch` (`status`, `next_attempt_at`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 告警发件箱（P3-2）· 分发器带走后即审计账，⛔ 删已分发行';

-- 3.21 ops_trace_span — 观测 trace span（P5-1）
-- 用途：waterfall/topology 展示的数据源。**从现有表派生、不埋点**：派生器（mall-ai jobs/ops_trace_build.py）
--   读订单/工作流现有行，按阶段词表产出 span 行；重派生按 (trace_kind, trace_id) 整组 UPSERT 覆盖，幂等。
-- 档位语义（缺段明示，⛔ 不造假时间）：OK=有始有终；PENDING=未完成（未开始或进行中，end NULL——
--   前置未到但终态未决的段也算未决，不算 SKIPPED）；SKIPPED=订单状态机断定该阶段不可能发生
--   （终态推断，如已取消单未付过的支付段）；MISSING=预期可能发生但现数据无据（缺段如实标缺）；
--   FAILED 暂为预留位，派生器首版不产出。
-- 授权面（upgrade-ops-user.sql G-129~G-131）：ops_writer SELECT/INSERT/UPDATE（UPSERT 派生），
--   reader / writer_admin 只读；⛔ 不给 DELETE —— span 行是派生审计，重派生走 UPSERT 不删行。
CREATE TABLE IF NOT EXISTS `ops_trace_span` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `trace_kind` ENUM('ORDER','AGENT_RUN','REPAIR_PLAN') NOT NULL COMMENT 'trace 类别：ORDER=订单生命周期 / AGENT_RUN=诊断 run / REPAIR_PLAN=修复计划',
  `trace_id` VARCHAR(64) NOT NULL COMMENT 'trace 键：订单号(order_sn) / run_id / 计划号',
  `span_name` VARCHAR(64) NOT NULL COMMENT '阶段名（派生器词表：create/pay/callback/deliver/receive/comment/close/cancel…）',
  `parent_span_id` BIGINT NULL COMMENT '父 span（同 trace 内；NULL=顶层）',
  `span_index` INT NOT NULL DEFAULT 0 COMMENT '同 trace 内展示序（派生时按阶段时间序写定）',
  `start_time` DATETIME NULL COMMENT '阶段开始；NULL=未开始（SKIPPED/MISSING 不造假时间）',
  `end_time` DATETIME NULL COMMENT '阶段完成；NULL=进行中（PENDING）',
  `status` ENUM('PENDING','OK','SKIPPED','MISSING','FAILED') NOT NULL DEFAULT 'PENDING' COMMENT '语义见段首注释；⛔ 缺段明示不编数据',
  `source_ref` VARCHAR(128) NULL COMMENT '来源行寻址（如 oms_order:123 / ops_workflow_step:45），只放表+键，禁业务载荷',
  `derived_at` DATETIME NOT NULL COMMENT '本次派生时刻（整组覆盖时刷新）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ops_trace_span` (`trace_kind`, `trace_id`, `span_name`),
  KEY `idx_ops_trace_span_trace` (`trace_kind`, `trace_id`, `span_index`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 观测 trace span（P5-1）· 从现有表派生不埋点，重派生整组 UPSERT，⛔ 手工行不许混入';

-- 3.22 ops_ai_rate_bucket — mall-ai 会员级共享限流桶（多实例档）
-- 用途：`mall.ai.rate-limit.backend=mysql` 时，各 worker/副本用同一张表做固定窗口计数；
--   单进程部署仍可用内存档（backend=memory，缺省）。计数主键 = (会员, 窗口起点)，
--   写入是 `INSERT ... ON DUPLICATE KEY UPDATE request_count = LAST_INSERT_ID(request_count+1)`，
--   数据库原子自增 ⇒ 多进程同时来不会少记；窗口起点按整窗对齐（数据库时钟），跨实例共享同一时钟源。
-- 语义：先加后判——被拒请求也计数（窗口内略偏严，但不会让被拒方额外受益）；
--   旧窗口由 store 按概率有界清理（保留 24 小时）。
-- 授权面（upgrade-ops-user.sql G-132~G-134）：ops_writer SELECT/INSERT/UPDATE/DELETE（计数 + 清理），
--   reader / writer_admin 只读。
CREATE TABLE IF NOT EXISTS `ops_ai_rate_bucket` (
  `member_id` BIGINT NOT NULL COMMENT '会员 id（唯一计数主体；与票里的 member_id 同源）',
  `window_start` DATETIME(3) NOT NULL COMMENT '固定窗口起点（按 window_seconds 整窗对齐，数据库时钟）',
  `request_count` INT NOT NULL DEFAULT 0 COMMENT '本窗口已计数（含被拒请求；先加后判）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`member_id`, `window_start`),
  KEY `idx_ai_rate_window` (`window_start`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='mall-ai 会员级共享限流桶（多实例档）· 数据库原子自增，旧窗口有界清理';

