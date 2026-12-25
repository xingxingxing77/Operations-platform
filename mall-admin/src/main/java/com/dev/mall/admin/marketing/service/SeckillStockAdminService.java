package com.dev.mall.admin.marketing.service;

import com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow;
import com.dev.mall.admin.marketing.dto.SeckillStockView;

import java.util.List;

/**
 * 秒杀库存预热与对账管理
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

    /**
     * 只读对账：逐个秒杀商品关联比对 Redis 余量与数据库目标余量，
     * 返回不一致的行（键丢失 / 数值漂移）。本方法零写入；要修正余量走 {@link #reconcile}（CAS + 审计记录）。
     */
    List<SeckillStockMismatchRow> mismatches(int limit);
}
