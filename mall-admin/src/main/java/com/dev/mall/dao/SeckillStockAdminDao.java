package com.dev.mall.dao;

import com.dev.mall.dto.SeckillStockView;
import org.apache.ibatis.annotations.Param;

/**
 * 秒杀库存预热所需的只读/审计 SQL（B4）。
 * 余量本身在 Redis，这里只取「总量、已占用、是否活动中、TTL」这些 DB 事实。
 */
public interface SeckillStockAdminDao {

    SeckillStockView selectStockView(@Param("seckillGoodsId") Long seckillGoodsId);

    int insertAudit(@Param("seckillGoodsId") Long seckillGoodsId,
                    @Param("sessionId") Long sessionId,
                    @Param("productId") Long productId,
                    @Param("operator") String operator,
                    @Param("mode") String mode,
                    @Param("oldValue") Integer oldValue,
                    @Param("newValue") Integer newValue);
}
