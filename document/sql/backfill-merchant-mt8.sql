-- B-MT8 存量迁移回填（零 DDL；幂等：重复执行第二遍各语句影响 0 行）
-- 依据：方案/商家维度与多租户/specs/迁移与切换规格.md §3；执行前先按 D92 做当场全量备份并在备份副本演练恢复。
-- 注意：本条必须在停写窗口内执行（admin/portal/gateway/search 全停，无在途写入）。

-- 1) 商品归属统一平台自营（新增列默认即 0，仅补 NULL）
UPDATE pms_product SET merchant_id = 0 WHERE merchant_id IS NULL;

-- 2) 购物车行归属从商品当前归属补齐（只补 NULL/0 且能对到非平台商品的；对不上商品或平台商品的保持 0）
UPDATE oms_cart_item c
  JOIN pms_product p ON p.id = c.product_id
  SET c.merchant_id = p.merchant_id
  WHERE (c.merchant_id IS NULL OR c.merchant_id = 0)
    AND p.merchant_id IS NOT NULL AND p.merchant_id <> 0;

-- 3) 每个存量父单（尚无任何子单）补 1 条 legacy=1 子单：merchant_id=0、六项金额取父单
--    sub_order_sn='L'+父单 id；status 按父单同值映射（父单 0..4；父单 5 按原值保留，但存量无 5）
INSERT INTO oms_sub_order
  (parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,
   freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount,
   refund_status, receiver_name, receiver_phone, receiver_province, receiver_city,
   receiver_region, receiver_detail_address, delivery_company, delivery_sn,
   delivery_time, receive_time, comment_time, close_time, auto_confirm_day,
   legacy, create_time, update_time)
SELECT o.id, CONCAT('L', o.id), 0, o.status, o.total_amount, o.pay_amount,
       o.freight_amount, o.promotion_amount, o.coupon_amount, o.integration_amount, 0.00,
       0, o.receiver_name, o.receiver_phone, o.receiver_province, o.receiver_city,
       o.receiver_region, o.receiver_detail_address, o.delivery_company, o.delivery_sn,
       o.delivery_time, o.receive_time, o.comment_time, o.modify_time, o.auto_confirm_day,
       1, o.create_time, o.modify_time
FROM oms_order o
LEFT JOIN oms_sub_order s ON s.parent_order_id = o.id
WHERE s.id IS NULL;

-- 4) 存量明细挂到该 legacy 子单（仅补空值）
UPDATE oms_order_item i
  JOIN oms_sub_order s ON s.parent_order_id = i.order_id AND s.legacy = 1
  SET i.sub_order_id = s.id
  WHERE i.sub_order_id IS NULL;

-- 5a) 存量售后单补齐子单/商家/明细（先按 order_id+product_id 在订单明细里唯一匹配；不猜）
UPDATE oms_order_return_apply a
  JOIN oms_order_item i
    ON i.order_id = a.order_id AND i.product_id = a.product_id
  JOIN oms_sub_order s
    ON s.id = i.sub_order_id AND s.parent_order_id = a.order_id AND s.legacy = 1
  SET a.order_item_id = i.id,
      a.sub_order_id = s.id,
      a.merchant_id = s.merchant_id,
      a.return_quantity = COALESCE(NULLIF(a.product_count, 0), 1),
      a.refund_request_no = COALESCE(a.refund_request_no, a.refund_trade_no)
  WHERE a.sub_order_id IS NULL
    AND (SELECT COUNT(*) FROM oms_order_item i2
          WHERE i2.order_id = a.order_id AND i2.product_id = a.product_id) = 1;

-- 5b) 同一订单同商品有多条明细时，用属性值对（旧文本“颜色：金色;内存：16G” vs 新 JSON 值）唯一命中；
--     命中不唯一或属性无法解析的留 NULL 并进残留清单（不猜）
UPDATE oms_order_return_apply a
  JOIN oms_order_item i
    ON i.order_id = a.order_id AND i.product_id = a.product_id
   AND CASE WHEN JSON_VALID(i.product_attr) THEN
         JSON_SEARCH(i.product_attr, 'one', SUBSTRING_INDEX(SUBSTRING_INDEX(REPLACE(REPLACE(a.product_attr, ':', '：'), ';', '；'), '；', 1), '：', -1)) IS NOT NULL
         AND JSON_SEARCH(i.product_attr, 'one', SUBSTRING_INDEX(REPLACE(REPLACE(a.product_attr, ':', '：'), ';', '；'), '：', -1)) IS NOT NULL
       ELSE FALSE END
  JOIN oms_sub_order s
    ON s.id = i.sub_order_id AND s.parent_order_id = a.order_id AND s.legacy = 1
  SET a.order_item_id = i.id,
      a.sub_order_id = s.id,
      a.merchant_id = s.merchant_id,
      a.return_quantity = COALESCE(NULLIF(a.product_count, 0), 1),
      a.refund_request_no = COALESCE(a.refund_request_no, a.refund_trade_no)
  WHERE a.sub_order_id IS NULL
    AND a.product_attr IS NOT NULL AND a.product_attr <> ''
    AND (SELECT COUNT(*) FROM oms_order_item i2
          WHERE i2.order_id = a.order_id AND i2.product_id = a.product_id
            AND CASE WHEN JSON_VALID(i2.product_attr) THEN
                  JSON_SEARCH(i2.product_attr, 'one', SUBSTRING_INDEX(SUBSTRING_INDEX(REPLACE(REPLACE(a.product_attr, ':', '：'), ';', '；'), '；', 1), '：', -1)) IS NOT NULL
                  AND JSON_SEARCH(i2.product_attr, 'one', SUBSTRING_INDEX(REPLACE(REPLACE(a.product_attr, ':', '：'), ';', '；'), '：', -1)) IS NOT NULL
                ELSE FALSE END) = 1;

-- 6) legacy 子单退款项投影一次性回填（口径同 OmsSubOrderMapper.refreshRefundStatus；无售后保持 0）
UPDATE oms_sub_order s
  SET s.refund_status = CASE
        WHEN EXISTS (SELECT 1 FROM oms_order_return_apply a
                     WHERE a.sub_order_id = s.id
                       AND (a.status IN (0, 1) OR (a.status = 2 AND (a.refund_status IS NULL OR a.refund_status <> 1)))) THEN 1
        WHEN (SELECT COALESCE(SUM(a.return_amount), 0) FROM oms_order_return_apply a
              WHERE a.sub_order_id = s.id AND a.refund_status = 1)
             >= (s.total_amount - COALESCE(s.promotion_amount, 0) - COALESCE(s.coupon_amount, 0) - COALESCE(s.integration_amount, 0))
             AND (s.total_amount - COALESCE(s.promotion_amount, 0) - COALESCE(s.coupon_amount, 0) - COALESCE(s.integration_amount, 0)) > 0 THEN 3
        WHEN EXISTS (SELECT 1 FROM oms_order_return_apply a
                     WHERE a.sub_order_id = s.id AND a.refund_status = 1) THEN 2
        WHEN EXISTS (SELECT 1 FROM oms_order_return_apply a
                     WHERE a.sub_order_id = s.id AND a.status = 3) THEN 4
        ELSE 0
      END
  WHERE s.legacy = 1
    AND s.refund_status <> CASE
        WHEN EXISTS (SELECT 1 FROM oms_order_return_apply a
                     WHERE a.sub_order_id = s.id
                       AND (a.status IN (0, 1) OR (a.status = 2 AND (a.refund_status IS NULL OR a.refund_status <> 1)))) THEN 1
        WHEN (SELECT COALESCE(SUM(a.return_amount), 0) FROM oms_order_return_apply a
              WHERE a.sub_order_id = s.id AND a.refund_status = 1)
             >= (s.total_amount - COALESCE(s.promotion_amount, 0) - COALESCE(s.coupon_amount, 0) - COALESCE(s.integration_amount, 0))
             AND (s.total_amount - COALESCE(s.promotion_amount, 0) - COALESCE(s.coupon_amount, 0) - COALESCE(s.integration_amount, 0)) > 0 THEN 3
        WHEN EXISTS (SELECT 1 FROM oms_order_return_apply a
                     WHERE a.sub_order_id = s.id AND a.refund_status = 1) THEN 2
        WHEN EXISTS (SELECT 1 FROM oms_order_return_apply a
                     WHERE a.sub_order_id = s.id AND a.status = 3) THEN 4
        ELSE 0
      END;
