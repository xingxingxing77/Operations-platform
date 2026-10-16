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
     * 支付实扣：按**单个 SKU** 一行一条，同时扣 {@code stock} 与回退 {@code lock_stock}。
     * 返回 0 行表示账面量不够扣（{@code stock} 或 {@code lock_stock} 低于本行的量），调用方必须当作失败处理，
     * 不许把 0 行当成功 —— 多行 CASE 的老写法就是在这里既看不出哪行没改、又能把两列写成负数。
     */
    int updateSkuStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    /**
     * 获取超时订单
     * @param minute 超时时间（分）
     * @param limit  本轮最多取几单（{@code null} = 不设上限，与改前逐字一致）；受控触发口的
     *               {@code batch_limit} 落在这里（注册表 `run_timeout_cancel_sweep.params_schema` 声明的那枚）
     */
    List<OmsOrderDetail> getTimeOutOrders(@Param("minute") Integer minute, @Param("limit") Integer limit);

    /**
     * 带剩余库存守卫地锁定单个 SKU 库存。
     * 返回 0 表示库存已被别的请求抢走，调用方必须失败而不是继续下单。
     */
    int lockSkuStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    /**
     * 订单角标计数（批30 N-4）：一条 {@code GROUP BY status} 问完，替代前端打 5 次
     * {@code list?status=N&pageSize=1} 取 total 的兜底。
     * 只数 {@code delete_status=0} 且 {@code status IN (0..4)} 的（5=无效订单不算任何一档，也不进 all）。
     */
    java.util.List<com.dev.mall.portal.domain.OrderStatusCountRow> countByStatus(@Param("memberId") Long memberId);

    /**
     * 批量修改订单状态。expectStatus 非空时只在当前状态匹配时才改，
     * 用于避开「超时取消」与「并发支付」互相覆盖。
     */
    int updateOrderStatus(@Param("ids") List<Long> ids,@Param("status") Integer status,
                          @Param("expectStatus") Integer expectStatus);

    /**
     * 带 {@code lock_stock >= count} 守卫地释放**单个 SKU** 的锁定库存。
     * 返回 0 行 = 要释放的量根本不在这行上（后台改过库存、手工修过数据、SKU 被删、老数据遗留）。
     * 订单状态 CAS 已经保证「同一单不会释放两次」，所以这一行的守卫只挡账实不符 ——
     * 没有它时老写法会把 {@code lock_stock} 写成负数，而可卖量 = {@code stock - lock_stock} ⇒ 负数等于凭空多出库存（超卖方向）。
     */
    int releaseSkuStockLock(@Param("skuId") Long skuId, @Param("count") Integer count);

}
