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

    /**
     * MO-M11-6b（D104-1）锁定账修复口的**现值读数**。行不存在返回 {@code null} ——
     * ⛔ 不能按 0 处理：「SKU 不存在」与「锁定量为 0」是两回事，后者是合法账面、前者必须拒。
     */
    Integer selectSkuLockStock(@Param("skuId") Long skuId);

    /**
     * MO-M11-6b 的 **Σ在途** 重算：该 SKU 名下「未支付且未删除」订单行的量之和。
     *
     * <p>🔴 谓词与 mall-admin 只读对账口 {@code PmsSkuStockDao.xml#selectStockAnomalies} 的派生表**逐字同源**
     * （{@code status=0 AND IFNULL(delete_status,0)=0}，按 {@code product_sku_id} 求和；秒杀单同样落
     * {@code oms_order}/{@code oms_order_item} ⇒ 一并覆盖）。两处口径一分叉，「只读口报出的偏差」就和
     * 「写口算出的目标值」对不上 —— 那等于修一次账面脏一次。
     */
    int selectSkuInflightQuantity(@Param("skuId") Long skuId);

    /**
     * MO-M11-6b 的**回写**：把 {@code lock_stock} 绝对值置为重算出的 Σ在途，带两道守卫。
     * <ol>
     *   <li>🔴 {@code id NOT IN (98, 102)}：证据行在 **SQL 的 WHERE 里**硬拒（AGENTS.md §2 —— 那两行的
     *       {@code -24}/{@code -8} 是改前无守卫 SQL 的一手证据，任何动作都不许洗掉）。服务层那半预检是给
     *       调用方看得懂的错误码，这一道是给「以后别的调用路径」兜底的，⛔ 二者取一。</li>
     *   <li>{@code IFNULL(lock_stock,0) = #{expectCurrent}}：CAS —— 只允许「从我刚读到的那一档」改出去。</li>
     * </ol>
     * 返回 0 行 = 行不存在 / 是证据行 / 账面已被别的手法动过，调用方 ⛔ 不许当成功。
     */
    int casReconcileSkuLockStock(@Param("skuId") Long skuId, @Param("target") Integer target,
                                 @Param("expectCurrent") Integer expectCurrent);

    /**
     * MO-A4（{@code reconcile_receive_status} 执行件）：收货修复的单行 CAS（注册表 lock_rule 逐字同源，
     * 谓词与 M11 工单 11-3 的会员侧条件更新同一形状）。
     *
     * <p>返回 0 行 = 并发已抢或状态不符（订单已不是「已发货」）⇒ 调用方按 409 拒，⛔ 不当成功。
     */
    int casRepairReceiveStatus(@Param("orderId") Long orderId);

    /**
     * MO-D104-3b（逐单库存偏差复算口）的**唯一一条读**：这单的账面行 + 订单自身的状态两列。
     *
     * <p>{@code FROM oms_order LEFT JOIN oms_order_item} —— 🔴 驱动表是订单不是行，所以：
     * <b>零行 ⇔ 订单不存在</b>（交服务层报 404），<b>有行但 {@code sku_id} 为 NULL ⇔ 订单没有商品行</b>
     * （另一种形状，⛔ 不许和「不存在」混成一个结论）。
     */
    List<java.util.Map<String, Object>> selectOrderStockDeltaRows(@Param("orderId") Long orderId);
}
