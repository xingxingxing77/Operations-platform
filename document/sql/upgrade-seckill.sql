-- 阶段一：秒杀下单链路所需表（只新增表，不改老表；回滚 = DROP TABLE）
-- 语义约定见 plan/api-contract-seckill.md

CREATE TABLE IF NOT EXISTS `oms_seckill_purchase` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `member_id` bigint NOT NULL COMMENT '会员ID',
  `session_id` bigint NOT NULL COMMENT '秒杀场次ID sms_flash_promotion_session.id',
  `product_id` bigint NOT NULL COMMENT '商品ID',
  `product_sku_id` bigint NOT NULL COMMENT '实际出货SKU（秒杀粒度只到商品，取该商品最小ID的规格）',
  `order_id` bigint DEFAULT NULL COMMENT '生成的订单ID',
  `order_sn` varchar(50) DEFAULT NULL COMMENT '订单号',
  `quantity` int NOT NULL COMMENT '购买数量',
  `idempotency_key` varchar(64) NOT NULL COMMENT '请求级幂等键，由前端生成',
  `cancelled` tinyint NOT NULL DEFAULT '0' COMMENT '是否已被超时取消消费端处理：0->否；1->是',
  `active_flag` tinyint GENERATED ALWAYS AS (IF(`cancelled` = 1, NULL, 1)) VIRTUAL COMMENT '限购兜底唯一键用：NULL=已超时取消可重买，1=仍占位',
  `create_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  -- T-19 甲档（2026-09-23）：「超时未付取消」后可重买；主动取消/在途/已付仍占位。
  -- 不能把 cancelled 直接塞进唯一键 —— 那样同一会员同场次只能被取消一次（第二次取消行会撞键）；
  -- MySQL 唯一索引不约束 NULL，所以用虚拟生成列：取消行在该列上是 NULL，彼此不冲突。
  UNIQUE KEY `uk_member_session_product_active` (`member_id`,`session_id`,`product_id`,`active_flag`) COMMENT '限购兜底：同一会员同一场次同一商品最多一条【未超时取消】的记录',
  -- 批348：幂等键绑会员（D4「命中须比对 memberId」的落库面）——跨账号共用一枚键值时不再互相去重
  UNIQUE KEY `uk_seckill_member_idempotency` (`member_id`,`idempotency_key`) COMMENT '请求级去重（绑会员）',
  KEY `idx_seckill_order_id` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COMMENT='秒杀购买记录';

-- ⚠️ 上面是「新库」形状。**已经建过表的库**（dev / 生产）不适用 CREATE TABLE IF NOT EXISTS，
-- 升级 DDL 与回滚脚本在 docs/backend/t19-rebuy-after-timeout-cancel-design.md §3 / §4（执行归用户/DBA）：
--   ① ALTER TABLE oms_seckill_purchase ADD COLUMN active_flag tinyint GENERATED ALWAYS AS (IF(cancelled = 1, NULL, 1)) VIRTUAL ... AFTER cancelled;
--   ② ADD UNIQUE KEY uk_member_session_product_active (member_id, session_id, product_id, active_flag);
--   ③ DROP INDEX uk_member_session_product;   ← 顺序不能反：先建新再删旧，中间那段才是「有兜底」的窗口
-- 本机 dev 库（mall）已于 2026-09-23 批18 由用户授权执行完三条，读数见 logs/2026-09-23-批18-*.md

-- 🔴 批348 追加（== 已建表库的幂等键升级；本机 dev 已按 D92 四步硬序执行，登记见 docs/database/schema-changes.md §批348）：
--   ALTER TABLE oms_seckill_purchase
--     ADD UNIQUE KEY uk_seckill_member_idempotency (member_id, idempotency_key) COMMENT '请求级去重（批348 绑会员：跨账号同一枚键值不再互相去重）',
--     DROP INDEX uk_seckill_idempotency_key;    ← 单条 ALTER 原子完成「先建新再删旧」，无无守卫窗口
-- 回滚：ADD UNIQUE uk_seckill_idempotency_key (idempotency_key), DROP INDEX uk_seckill_member_idempotency;
--        ⚠️ 回滚前先查 GROUP BY idempotency_key HAVING COUNT(*)>1 为空（绑会员后跨账号同键是合法数据）

-- 库存预热审计（B4：preheat 必须有重入防护，且每次改写都要留痕）
CREATE TABLE IF NOT EXISTS `oms_seckill_stock_audit` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `seckill_goods_id` bigint NOT NULL COMMENT 'sms_flash_promotion_product_relation.id',
  `session_id` bigint NOT NULL,
  `product_id` bigint NOT NULL,
  `operator` varchar(64) NOT NULL COMMENT '操作人（后台账号）',
  `mode` varchar(16) NOT NULL COMMENT 'PREHEAT / RECONCILE',
  `old_value` int DEFAULT NULL COMMENT '改写前 Redis 余量，NULL 表示键原本不存在',
  `new_value` int NOT NULL COMMENT '改写后 Redis 余量',
  `create_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_seckill_audit_goods` (`seckill_goods_id`,`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COMMENT='秒杀库存预热审计';
