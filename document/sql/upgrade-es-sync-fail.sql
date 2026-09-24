-- 批24：ES 单条同步的**失败账 + 可重放**（解 D53 代价①「进程重启会丢、且没有失败表可补」与代价②「队列满了只丢弃」）。
-- 背景：批21 乙档把「刷不动」处理成「只告警 + 指标 + 兜底靠手工 importAll」。告警这一半已实测（4 发退避 + product.index.sync.fail），
--       但**丢了哪几个商品**这件事当时只留在日志文本里 ⇒ 没有任何地方能问出「现在 ES 欠谁一次刷新」。这张表就是把那句日志落成行。
-- 方案与代价记 docs/decisions.md（D54）；台账见 docs/database/schema-changes.md 第 8 行；端点契约见 docs/api/product-admin.md。
--
-- 🔴 执行状态：**仅本机 dev 库 `mall` 已执行**（2026-09-24，用户明确授权我方执行）；生产/其他环境仍未执行，执行权归用户/DBA。
--
-- 口径：
--   ① 只新增表，**不改任何老表** ⇒ 回滚 = DROP TABLE，老代码零感知（对齐 schema-changes.md 的「本期只加不删」）。
--   ② 不用 ENUM（ENUM 语义放 Service 层常量）：fail_reason / attempted_action / status 三列都是 VARCHAR + 注释列举取值。
--   ③ 不加唯一键。同一商品可以有多条 PENDING（例如连改两次、中间一次刷失败），重放端点按 product_id 取最新一条去刷、
--      刷成功把该商品名下所有 PENDING 一并标 RESOLVED ⇒ 不需要"一商品一行"的键，加了反而丢掉失败历史。
--   ④ 写入方是 mall-admin 一个服务 ⇒ 只进 IT 夹具的 admin 那份脚本清单（mall-portal / mall-search 的表数断言 78 不动）。
--
-- 前置核对（执行者必读）：
--   ① 表不存在：SELECT COUNT(*) FROM information_schema.tables
--      WHERE table_schema='<库>' AND table_name='pms_es_sync_fail_log';   -- 期望 0
--   ② 本表是**旁账**，不参与任何业务写事务 ⇒ 建表失败不影响商品写，只影响失败可追溯性。
--   ③ 上线顺序照 schema-changes.md 的固定姿势：DDL → 应用滚动。代码侧无需开关（写不进去就只退化成本批之前的"只告警"）。
--
-- 回滚（🔴 先回滚代码里那三处落表调用，再删表；本表写入全部包在 try/catch 里，所以反序也只是刷一行日志，不会打断业务写）：
--   DROP TABLE IF EXISTS pms_es_sync_fail_log;
--   删表前留底：SELECT product_id, fail_reason, attempts, last_error, create_time
--               FROM pms_es_sync_fail_log WHERE status = 'PENDING' ORDER BY id;

CREATE TABLE IF NOT EXISTS `pms_es_sync_fail_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `product_id` bigint NOT NULL COMMENT 'pms_product.id。队列满 / 停机这两种是"执行之前就丢了"，所以只记要刷谁、不记动作',
  `fail_reason` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'give_up=重试到上限仍失败 / queue_full=待处理队列满被丢弃 / task_error=同步任务自己抛异常 / shutdown=停机时队列里没跑完的残留',
  `attempted_action` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL
      COMMENT '已经判过"该建还是该删"的那次动作：index / remove；执行前就丢的取 NULL',
  `attempts` int NOT NULL DEFAULT 1 COMMENT '累计尝试次数（含重放时补的那几次），只在同一条 PENDING 上累加',
  `last_error` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL
      COMMENT '最后一手的失败读数：异常类名 + message，或本仓失败体 "HTTP 200 + body code=..."',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING'
      COMMENT 'PENDING=ES 还欠这个商品一次刷新 / RESOLVED=重放已成功（保留行做审计，不删）',
  `replay_time` datetime DEFAULT NULL COMMENT '重放成功的时刻；PENDING 时为 NULL',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_status_create` (`status`,`create_time`) COMMENT '对账只读 PENDING 那一截，按时间取最近若干条',
  -- 🔴 这条不是可选项：同步成功时要顺手销账（UPDATE ... WHERE product_id=? AND status='PENDING'），
  --    没这个索引 = 每一次商品写成功都全表扫一遍本表 ⇒ 旁账把主链路拖慢。
  KEY `idx_product_status` (`product_id`,`status`) COMMENT '销账与重放都按商品取行'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='商品 ES 单条同步失败账（批24）';
