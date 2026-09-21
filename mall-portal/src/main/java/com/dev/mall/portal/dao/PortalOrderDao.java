package com.dev.mall.portal.dao;

import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.portal.domain.OmsOrderDetail;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 前台订单自定义Dao
 */
public interface PortalOrderDao {
    /**
     * 获取订单及下单商品详情
     */
    OmsOrderDetail getDetail(@Param("orderId") Long orderId);

    /**
     * 修改 pms_sku_stock表的锁定库存及真实库存
     */
    int updateSkuStock(@Param("itemList") List<OmsOrderItem> orderItemList);

    /**
     * 获取超时订单
     * @param minute 超时时间（分）
     */
    List<OmsOrderDetail> getTimeOutOrders(@Param("minute") Integer minute);

    /**
     * 带剩余库存守卫地锁定单个 SKU 库存。
     * 返回 0 表示库存已被别的请求抢走，调用方必须失败而不是继续下单。
     */
    int lockSkuStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    /**
     * 批量修改订单状态。expectStatus 非空时只在当前状态匹配时才改，
     * 用于避开「超时取消」与「并发支付」互相覆盖。
     */
    int updateOrderStatus(@Param("ids") List<Long> ids,@Param("status") Integer status,
                          @Param("expectStatus") Integer expectStatus);

    /**
     * 解除取消订单的库存锁定
     */
    int releaseSkuStockLock(@Param("itemList") List<OmsOrderItem> orderItemList);

}
