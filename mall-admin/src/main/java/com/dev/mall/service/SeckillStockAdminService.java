package com.dev.mall.service;

import com.dev.mall.dto.SeckillStockView;

/**
 * 秒杀库存预热管理（B4）
 */
public interface SeckillStockAdminService {

    /**
     * 查看某个秒杀商品的场次总量、已占用与 Redis 当前余量
     */
    SeckillStockView stock(Long seckillGoodsId);

    /**
     * 预热。键不存在时无条件写入；已存在时属于「活动中重置」，必须带 expectedRemaining 做 CAS。
     */
    SeckillStockView preheat(Long seckillGoodsId, Integer expectedRemaining, String operator);

    /**
     * 校对模式：把余量按「场次总量 - 未取消已购量」重算，用于兜住进程在扣减与建单之间崩溃的偏差
     */
    SeckillStockView reconcile(Long seckillGoodsId, String operator);
}
