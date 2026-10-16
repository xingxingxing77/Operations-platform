-- MO-D104-7b：支付域事件台账 `ops_trade_event`（**兼作事务性 Outbox**）
-- 立项 = 决策 **D104 第 7 条**（用户 2026-10-17 批复）；施工真源 = `plan/2026-10-17-M9-支付域事件化-施工细化稿.md`。
-- 物理事实（细化稿 §1 一手勘察）：改前 `paySuccess` 的事务体里**零事件、零 MQ、零 ES** ⇒ 支付域是「零消息」的，
-- 诊断域 H1（回调未送达）与 H2（回调到达但被拒）今天**无法区分** —— 这张表就是为了让它们能区分。
--
-- 三条口径（决策 D2/D3/D5 的落库形状，⛔ 后来人别改形）：
--   ① 第一跳 **⛔ 不投 RabbitMQ** ⇒ `published_at` 刻意留空位（全表 NULL）。真出现第二个下游消费者时才补 relay，
--      那一刻这列才有语义；翻案条件见细化稿 §6-D2。现在建队列 = 把 T-18 那类「队列参数建后不可改」的债埋进交易链。
--   ② 台账与 Outbox **合一一张表**（D3）⇒ ⛔ 不拆「投递账」。
--   ③ 写失败 = **同事务回滚**（D5）⇒ 本表的 INSERT 与 `oms_order` 的状态 CAS 在同一个事务里，
--      靠支付宝重发通知收敛。⚠️ 这与 `pms_es_sync_fail_log` 的「try/catch 旁账、失败不阻断主流程」**不是一族**：
--      那条是「钱已扣、账没记」的不可逆分裂，这里是「什么都没发生、可重放」⇒ ⛔ 别把那张表的形制抄过来。
--   ④ 幂等靠 `uk_trade_event_idempotency`（D4「至少一次」）：同一来源阶段只一行，重发不重复；
--      H1（回调压根没来）本质是「少一次」，任何投递语义都补不了 ⇒ 靠查单口对账补，⛔ 别承诺恰好一次。
--   ⑤ `payload` 用 **JSON 类型** + 每行带 `schema_version`（D8，首例 T-53 已在用 JSON 列），⛔ 塞 TEXT 让 Agent 正则抓。
--
-- 🔴 授权面（细化稿 §2-4 + 判据 T6）：本表**刻意不进** `upgrade-ops-user.sql` 的任何 GRANT 段
--   ⇒ `ops_reader` / `ops_writer` 对它一律 1142。读法只走 D104-7c 的只读 HTTP 口（内部凭据门控）。
--   这不松动 M1 那条已实测的安全性质（`OpsAccountGuardIT` 的授权清单逐条不动）。
--
-- 字符序：所有字符串列显式 `utf8mb4_unicode_ci` —— 与 ops 九表同值。⛔ 别省：
--   `OpsRoutineBehaviorIT` 的 `shippedCollationMismatchCount` 拿 `ops\_%` 的 `DISTINCT COLLATION_NAME` 当标量子查询，
--   多一种排序规则会让那枚子查询回两行（1242），红的是一整枚 M1e 判据、看着像产品坏了。
--
-- 前置核对（执行者必读）：
--   SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='mall' AND table_name='ops_trade_event';  -- 期望 0
-- 回滚（照细化稿 §8 的顺序，⛔ 反序）：先把 `mall.trade-event.enabled` 置 false（代码侧首行短路），再
--   DROP TABLE IF EXISTS `ops_trade_event`;   -- 本表无外键、无被引用列，老代码零感知

CREATE TABLE IF NOT EXISTS `ops_trade_event` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `event_type` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'order.paid / pay.callback.received / pay.callback.rejected（值域在 Java 侧 TradeEventType，⛔ 不用 ENUM）',
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '入账入口：alipay-notify / pay-query / dev-ops / ops-repair；回调面 alipay-notify；unknown = 走旧的无源入口',
  `order_id` BIGINT UNSIGNED NULL COMMENT 'oms_order.id；回调被拒且订单查不到时可以为 NULL',
  `order_sn` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '通道回传的 out_trade_no，诊断读它比读 id 直接',
  `schema_version` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'v1'
      COMMENT 'payload 的形状版本；改 payload 结构要升它（照 D104 的摘要升版口径）',
  `payload` JSON NULL COMMENT '事件载荷：入账记 pay_type/明细行数，回调记通道关键读数与拒因；⛔ 不放金额以外的凭据类字段',
  `idempotency_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '<event_type>:<order_id 或 out_trade_no>，唯一键 D4；191 = utf8mb4 下索引 767 B 上限',
  `published_at` DATETIME NULL COMMENT '🔴 恒 NULL = 第一跳不投 MQ 的物理证据（D2）；relay 落地那一刻才写',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_trade_event_idempotency` (`idempotency_key`),
  KEY `idx_trade_event_order` (`order_id`, `event_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
    COMMENT='支付域事件台账（兼事务性 Outbox）· MO-D104-7b · 读法只走只读 HTTP 口，ops_* 账号无授权';
