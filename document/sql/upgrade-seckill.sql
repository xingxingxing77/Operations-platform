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
  `create_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_member_session_product` (`member_id`,`session_id`,`product_id`) COMMENT '限购兜底：Redis被清库或预热竞态时防重复购买',
  UNIQUE KEY `uk_seckill_idempotency_key` (`idempotency_key`) COMMENT '请求级去重',
  KEY `idx_seckill_order_id` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COMMENT='秒杀购买记录';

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
