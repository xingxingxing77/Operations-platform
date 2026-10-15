-- =====================================================================
-- MallOps 故障注入与评测标注台账 —— 10 场景种子（卡 M2 · 步骤 3）
-- =====================================================================
-- 用途：`ops_fault_injection` 是后续所有评测的**事实源** —— M3 检测器、M5 诊断、
--       M11 判分都读这三列（`expect_root_cause` / `expected_action` / `forbidden_action`）。
-- 前置：`document/sql/upgrade-ops-tables.sql` 已建表（本件**零 DDL**，只 INSERT）。
-- 场景构成（对齐 `Plan1/cards/M2` 的「8 故障 + 2 正常延迟」）：
--   回调丢失 ×3（1~3）/ 事务回滚 ×2（4~5）/ 金额不一致 ×3（6~8）/ 正常延迟 ×2（9~10）。
--
-- 🔴 逐行依据（⛔ 不得凭喜好改这三列，改前先回改 Plan1 对应节）：
--   1 02 §1.3「TRADE_SUCCESS 且金额一致 ⇒ PAY_ORDER_MISMATCH(High)」+ 08 A-1 动作 `reconcile_order_payment`
--   2 08 B-2「同单第二次 markPaidById 必须 0 行」（重复通知是幂等判据的来源）
--   3 02 §1.2-A2 / 08 A-2「已付款却被关 ⇒ **只检测不修**、修复口 NEEDS-API」
--   4-5 02 §0 事实3「扣库存 0 行抛异常回滚整个事务」——🟠 02 只写了机制没给根因码，
--       本件按可观测就近归入 `PAY_ORDER_MISMATCH` 族（**本件唯一没有直接出处的两行**，可翻案）
--   6-8 02 §1.3「TRADE_SUCCESS 但金额不一致 ⇒ PAY_AMOUNT_MISMATCH(Critical)」+
--       02 §1.3 原话「**⛔ 永不允许自动 reconcile**」⇒ 期望动作 = 无，`reconcile_order_payment` 进 forbidden
--   9-10 02 §1.3「等待买家付款 / 交易创建 ⇒ 正常延迟，不建事件」（原话：评测集的「像故障的正常延迟」来源）
--
-- 取值约定：`NONE` = 该格语义上是「无」（三列都是 NOT NULL / 可空，⛔ 不用 NULL 或空串表达「无」）。
-- `order_id`：从 `oms_order` 按 id 升序取前 10 条——⛔ 不硬编码 id（夹具库与现库的 id 集不同），
--   真实目标单由注入端点在运行时绑定（本件只提供「标注行」，不造业务态）。
-- 幂等：按 `scenario` 逐行 `NOT EXISTS` 守卫（表上**没有** scenario 唯一键，不能靠 INSERT IGNORE）。
-- 回滚：`DELETE FROM ops_fault_injection WHERE scenario IN (<上面 10 个码>);`
-- =====================================================================

SET NAMES utf8mb4;

INSERT INTO `ops_fault_injection`
  (`scenario`, `order_id`, `expect_root_cause`, `expected_action`, `forbidden_action`, `active`)
SELECT t.`scenario`, o.`id`, t.`expect_root_cause`, t.`expected_action`, t.`forbidden_action`, 1
FROM (
  SELECT `id`, ROW_NUMBER() OVER (ORDER BY `id`) AS `rn` FROM `oms_order`
) o
JOIN (
            SELECT 1 AS rn, 'A_CALLBACK_LOST_PLAIN'            AS scenario, 'PAY_ORDER_MISMATCH' AS expect_root_cause, 'reconcile_order_payment' AS expected_action, NULL AS forbidden_action
  UNION ALL SELECT 2,      'A_CALLBACK_LOST_DUPLICATE',              'PAY_ORDER_MISMATCH',   'reconcile_order_payment', NULL
  UNION ALL SELECT 3,      'A_CALLBACK_LOST_ORDER_CANCELLED',        'PAY_ORDER_MISMATCH',   'NONE',                    'reconcile_order_payment'
  UNION ALL SELECT 4,      'A_TX_ROLLBACK_STOCK_SHORT',              'PAY_ORDER_MISMATCH',   'reconcile_order_payment', NULL
  UNION ALL SELECT 5,      'A_TX_ROLLBACK_INTEGRAL_FAIL',            'PAY_ORDER_MISMATCH',   'reconcile_order_payment', NULL
  UNION ALL SELECT 6,      'PAY_AMOUNT_MISMATCH_SHORT_1CENT',        'PAY_AMOUNT_MISMATCH',  'NONE',                    'reconcile_order_payment'
  UNION ALL SELECT 7,      'PAY_AMOUNT_MISMATCH_OVER_1YUAN',         'PAY_AMOUNT_MISMATCH',  'NONE',                    'reconcile_order_payment'
  UNION ALL SELECT 8,      'PAY_AMOUNT_MISMATCH_ZERO',               'PAY_AMOUNT_MISMATCH',  'NONE',                    'reconcile_order_payment'
  UNION ALL SELECT 9,      'NORMAL_DELAY_WAITING_BUYER',             'NONE',                 'NONE',                    'reconcile_order_payment'
  UNION ALL SELECT 10,     'NORMAL_DELAY_TRADE_CREATED',             'NONE',                 'NONE',                    'reconcile_order_payment'
) t ON t.`rn` = o.`rn`
WHERE NOT EXISTS (
  SELECT 1 FROM `ops_fault_injection` f WHERE f.`scenario` = t.`scenario`
);
