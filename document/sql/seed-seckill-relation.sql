-- 秒杀关系数据补齐：41/47 行的秒杀价/场次可售量/每人限购为 NULL，
-- 这类行不进抢购链路（后端按「未配置完成」剔除），前台也就只显示原价。
-- 口径：秒杀价 = 促销价（无促销价则原价）打 9 折；每场 100 件；每人限购 1 件。
-- 限购设 1 是为了和 oms_seckill_purchase 的唯一索引（会员+场次+商品）保持一致。
UPDATE sms_flash_promotion_product_relation r
    JOIN pms_product p ON p.id = r.product_id
SET r.flash_promotion_price = ROUND(IFNULL(NULLIF(p.promotion_price, 0), p.price) * 0.9, 2),
        r.flash_promotion_count = IFNULL(r.flash_promotion_count, 100),
        r.flash_promotion_limit = IFNULL(r.flash_promotion_limit, 1)
WHERE r.flash_promotion_price IS NULL
   OR r.flash_promotion_count IS NULL
   OR r.flash_promotion_limit IS NULL;
