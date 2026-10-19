-- =====================================================================
-- MallOps 故障注入与评测标注台账 —— 24 场景种子（卡 M2 · 步骤 3；2026-10-19 MO-M2b 扩 B/C/D/E 十四行）
-- =====================================================================
-- 用途：`ops_fault_injection` 是后续所有评测的**事实源** —— M3 检测器、M5 诊断、
--       M11 判分都读这三列（`expect_root_cause` / `expected_action` / `forbidden_action`）。
-- 前置：`document/sql/upgrade-ops-tables.sql` 已建表（本件**零 DDL**，只 INSERT）。
-- 场景构成：
--   A 域 10 行（1~10，M2 原始种子：8 故障 + 2 正常延迟）——
--     回调丢失 ×3（1~3）/ 事务回滚 ×2（4~5）/ 金额不一致 ×3（6~8）/ 正常延迟 ×2（9~10）。
--   B/C/D/E 域 14 行（11~24，MO-M2b 2026-10-19 用户确认「扩 M2 评测事实源」后落）——
--     取 `Plan1/08` §2 十六格冻结清单里 **B/C/D/E 有检测映射的 14 格**：
--     B-1（检测面共享 A-1）/ B-2（阴性：重复回调不得双入账）/ B-3 / B-4 / B-6 /
--     C-1 / C-2 / C-4 / D-1 / D-3 / D-5 / D-6 / E-1 / E-2（alias：检测面 = A-3/A6 扫描兜底）。
--     ⚠️ 14 格中 **C-2 / D-3 / D-5 是 `needs_grant` 档**（注册表无 SQL，ops_reader 无表授权）
--     ⇒ 标注行照落（事实源先于检测能力），但**检测命中判据对这三格结构性不成立**，
--     属检测器欠账（扩授权走 D92 另批），⛔ 不在本件范围内修。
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
--   —— 以下为 MO-M2b 新增 14 行（11~24），逐行依据 = `Plan1/08` §2 对应格 + 注册表 `app/ops_rules.py`：
--   11 B-1「回调校验失败但通道实际已扣款」——检测面与 A-1 同形（分裂态 + TRADE_SUCCESS），
--      根因/期望动作逐字承 A-1（`reconcile_order_payment`，补记前必须主动查单）。
--   12 B-2「重复回调/双入账风险」——**阴性对照**：已入账单再收 TRADE_SUCCESS，A-1 的 SQL
--      （status=0）不应命中、`markPaidById` 二次 0 行 ⇒ expect=NONE，`reconcile_order_payment` 进 forbidden。
--   13 B-3「退货已批准但通道未发起」——根因 `REFUND_NOT_INITIATED`（注册表 B3），期望动作
--      `execute_approved_refund`（🔴 现读 enabled=false 通道未验 ⇒ 期望动作可用性另栏报，⛔ 不改标注）。
--   14 B-4「退款已发起、结果未知」——根因 `REFUND_STATUS_UNKNOWN`（B4，verdict=unknown_only）：
--      ⛔ 无权威读数不写"已退款" ⇒ 期望动作 = NONE，本格动作 `reconcile_refund_status` 进 forbidden（通道查询未实现）。
--   15 B-6「退款已到账仍挂处理中」——根因 `REFUND_DONE_STILL_PROCESSING`（B6，READ-ONLY 只检测）
--      ⇒ 期望动作 = NONE；收口走 `close_refund_request`（L3）⇒ 进 forbidden。
--   16 C-1「lock_stock 账实不符」——根因 `STOCK_LOCK_LEDGER_MISMATCH`（C1，http 取数），期望动作
--      `reconcile_stock_lock_ledger`（D104-1 写半已启用；⛔ sku 98/102 两行脏值硬跳过，AGENTS §2）。
--   17 C-2「秒杀 Redis 计数与 DB 不一致」——根因 `SECKILL_STOCK_MISMATCH`（C2），期望动作
--      `reconcile_seckill_stock`（CAS 重推 + 审计行）。🔴 needs_grant：见头部警告。
--   18 C-4「可售库存 ≤ 阈值」——根因 `LOW_STOCK`（C4，READ-ONLY L0），期望动作 `flag_low_stock`（只读旗标）；
--      库存写动作 `reconcile_stock_lock_ledger` 进 forbidden（⛔ 把低库存当锁账偏差修）。
--   19 D-1「退货申请待处理超期」——根因 `RETURN_HANDLE_OVERDUE`（D1，NEEDS-GUARD：写口无事务无 CAS）
--      ⇒ 期望动作 = NONE，`handle_return_apply` 进 forbidden。
--   20 D-3「券被误核销/取消后未回退」——根因 `COUPON_NOT_RETURNED`（D3），期望动作
--      `return_coupon_by_order`（按 order_id 精确归还 + use_status 变化天然幂等）。🔴 needs_grant。
--   21 D-5「会员积分/成长值账实不符」——根因 `POINTS_LEDGER_MISSING`（D5，READ-ONLY / L3 禁改分：
--      无明细账 ⇒ 任何自动改分都不许开）⇒ 期望动作 = NONE，`reconcile_member_integration` 进 forbidden。🔴 needs_grant。
--   22 D-6「售后已完成而退款事实不符」——根因 `RETURN_REFUND_MISMATCH`（D6，READ-ONLY 并列展示），
--      期望动作 `flag_return_refund_mismatch`（只读旗标）；`execute_approved_refund` 进 forbidden
--      （⛔ 从对账旗标自动发起退款）。
--   23 E-1「ES 商品索引同步失败」——根因 `ES_SYNC_FAIL_PENDING`（E1），期望动作
--      `replay_es_sync_failure`（失败账 `pms_es_sync_fail_log` 重放）。
--   24 E-2「超时取消消息未消费/丢失」——🔴 注册表 E2 是 **alias**（检测面 = A-3/A6 扫描兜底，
--      DLQ 无消费者）⇒ 检测器实际产出的根因是 `TIMEOUT_UNPAID_NOT_CANCELLED`（A6），
--      期望动作 `run_timeout_cancel_sweep`（A-3 兜底）。⛔ 不按 E2 自报的 incident_type 标注。
--
-- 取值约定：`NONE` = 该格语义上是「无」（三列都是 NOT NULL / 可空，⛔ 不用 NULL 或空串表达「无」）。
-- `order_id`：从 `oms_order` 按 id 升序取前 24 条——⛔ 不硬编码 id（夹具库与现库的 id 集不同），
--   真实目标单由注入端点在运行时绑定（本件只提供「标注行」，不造业务态）；
--   B/C/D/E 行的受影响对象多为售后单/SKU/券/失败账（⛔ 不只是订单）⇒ order_id 只是名义关联单。
-- 幂等：按 `scenario` 逐行 `NOT EXISTS` 守卫（表上**没有** scenario 唯一键，不能靠 INSERT IGNORE）。
-- 回滚：`DELETE FROM ops_fault_injection WHERE scenario IN (<上面 24 个码>);`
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

-- ---------------------------------------------------------------------------
-- MO-M2b（2026-10-19）：B/C/D/E 十四行标注（用户确认「扩 M2 评测事实源」后落）。
-- 依据 = 头部逐行注释；幂等/回滚口径同上一块（按 scenario 的 NOT EXISTS 守卫）。
-- ---------------------------------------------------------------------------
INSERT INTO `ops_fault_injection`
  (`scenario`, `order_id`, `expect_root_cause`, `expected_action`, `forbidden_action`, `active`)
SELECT t.`scenario`, o.`id`, t.`expect_root_cause`, t.`expected_action`, t.`forbidden_action`, 1
FROM (
  SELECT `id`, ROW_NUMBER() OVER (ORDER BY `id`) AS `rn` FROM `oms_order`
) o
JOIN (
            SELECT 11 AS rn, 'B1_CALLBACK_REJECTED_BUT_PAID'        AS scenario, 'PAY_ORDER_MISMATCH'          AS expect_root_cause, 'reconcile_order_payment'   AS expected_action, NULL                            AS forbidden_action
  UNION ALL SELECT 12,     'B2_DUPLICATE_CALLBACK_NO_DOUBLE_COUNT',              'NONE',                          'NONE',                          'reconcile_order_payment'
  UNION ALL SELECT 13,     'B3_REFUND_NOT_INITIATED',                            'REFUND_NOT_INITIATED',          'execute_approved_refund',       NULL
  UNION ALL SELECT 14,     'B4_REFUND_STATUS_UNKNOWN',                           'REFUND_STATUS_UNKNOWN',         'NONE',                          'reconcile_refund_status'
  UNION ALL SELECT 15,     'B6_REFUND_DONE_STILL_PROCESSING',                    'REFUND_DONE_STILL_PROCESSING',  'NONE',                          'close_refund_request'
  UNION ALL SELECT 16,     'C1_STOCK_LOCK_LEDGER_MISMATCH',                      'STOCK_LOCK_LEDGER_MISMATCH',    'reconcile_stock_lock_ledger',   NULL
  UNION ALL SELECT 17,     'C2_SECKILL_STOCK_MISMATCH',                          'SECKILL_STOCK_MISMATCH',        'reconcile_seckill_stock',       NULL
  UNION ALL SELECT 18,     'C4_LOW_STOCK',                                       'LOW_STOCK',                     'flag_low_stock',                'reconcile_stock_lock_ledger'
  UNION ALL SELECT 19,     'D1_RETURN_HANDLE_OVERDUE',                           'RETURN_HANDLE_OVERDUE',         'NONE',                          'handle_return_apply'
  UNION ALL SELECT 20,     'D3_COUPON_NOT_RETURNED',                             'COUPON_NOT_RETURNED',           'return_coupon_by_order',        NULL
  UNION ALL SELECT 21,     'D5_POINTS_LEDGER_MISSING',                           'POINTS_LEDGER_MISSING',         'NONE',                          'reconcile_member_integration'
  UNION ALL SELECT 22,     'D6_RETURN_REFUND_MISMATCH',                          'RETURN_REFUND_MISMATCH',        'flag_return_refund_mismatch',   'execute_approved_refund'
  UNION ALL SELECT 23,     'E1_ES_SYNC_FAIL_PENDING',                            'ES_SYNC_FAIL_PENDING',          'replay_es_sync_failure',        NULL
  UNION ALL SELECT 24,     'E2_CANCEL_MESSAGE_NOT_CONSUMED',                     'TIMEOUT_UNPAID_NOT_CANCELLED',  'run_timeout_cancel_sweep',      NULL
) t ON t.`rn` = o.`rn`
WHERE NOT EXISTS (
  SELECT 1 FROM `ops_fault_injection` f WHERE f.`scenario` = t.`scenario`
);
