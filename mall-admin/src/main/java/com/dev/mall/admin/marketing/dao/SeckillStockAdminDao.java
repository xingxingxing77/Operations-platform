package com.dev.mall.admin.marketing.dao;

import com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow;
import com.dev.mall.admin.marketing.dto.SeckillStockView;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 秒杀库存预热所需的只读/审计 SQL（B4）。
 * 余量本身在 Redis，这里只取「总量、已占用、是否活动中、TTL」这些 DB 事实。
 */
public interface SeckillStockAdminDao {

    SeckillStockView selectStockView(@Param("seckillGoodsId") Long seckillGoodsId);

    /**
     * MO-M2d（C-2 检测面）：促销日期在窗内（{@code pr.status=1 AND start_date<=CURDATE()<=end_date}）
     * 的**全部**活动关联的库存视图，按 id 升序 —— 逐行再由服务层比对 Redis 余量（Redis 侧不进 SQL）。
     */
    List<SeckillStockView> selectActiveStockViews(@Param("limit") int limit);

    int insertAudit(@Param("seckillGoodsId") Long seckillGoodsId,
                    @Param("sessionId") Long sessionId,
                    @Param("productId") Long productId,
                    @Param("operator") String operator,
                    @Param("mode") String mode,
                    @Param("oldValue") Integer oldValue,
                    @Param("newValue") Integer newValue);
}
