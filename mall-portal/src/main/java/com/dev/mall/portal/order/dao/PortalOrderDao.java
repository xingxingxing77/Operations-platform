package com.dev.mall.portal.order.dao;

import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.portal.order.dto.OmsOrderDetail;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 前台订单自定义Dao
 */
public interface PortalOrderDao {
    /**
     * 某天已有订单号里的最大序号（Redis 计数器丢失/落后时补计数用）。
     * 订单号 = 8 位日期 + 2 位来源 + 2 位支付方式 + 6 位以上序号，序号从第 13 位起；
     * 只认纯数字且长度 >= 18 的行，避免把历史异常单号算进来。
     */
    Long selectMaxOrderSnSequence(@Param("date") String date);

    /** 按 (会员, 下单请求号) 查已有订单 id：Redis 幂等键丢了/过期后回头看库，避免同请求号重复建单。 */
    Long selectOrderIdBySubmitRequestNo(@Param("memberId") Long memberId,
                                        @Param("submitRequestNo") String submitRequestNo);
    /**
     * 获取订单及下单商品详情
     */
    OmsOrderDetail getDetail(@Param("orderId") Long orderId);

    /**
     * 支付实扣：按单个 SKU 一行一条地扣 {@code stock} 并回退 {@code lock_stock}。
     * 返回 0 行表示账面量不够扣（{@code stock} 或 {@code lock_stock} 低于本行的量），调用方必须当作失败处理，
     * 不能把 0 行当成功 —— 多行 CASE 的老写法就是在这里既看不出哪行没改、又能把两列写成负数。
     */
    int updateSkuStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    /**
     * 获取超时订单
     * @param minute 超时时间（分）
     * @param limit  本轮最多取几单（{@code null} = 不设上限，与逐单全扫等价）；定时任务控制端
     *               传入的 {@code batch_limit} 落在这里（任务注册表 {@code run_timeout_cancel_sweep.params_schema} 声明的字段）
     */
    List<OmsOrderDetail> getTimeOutOrders(@Param("minute") Integer minute, @Param("limit") Integer limit);

    /**
     * 带剩余库存守卫地锁定单个 SKU 库存。
     * 返回 0 表示库存已被别的请求抢走，调用方必须失败而不是继续下单。
     */
    int lockSkuStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    /**
     * 订单角标计数：一条 {@code GROUP BY status} 问完，替代前端打 5 次
     * {@code list?status=N&pageSize=1} 取 total 的兜底。
     * 只数 {@code delete_status=0} 且 {@code status IN (0..4)} 的（5=无效订单不算任何一档，也不进 all）。
     */
    java.util.List<com.dev.mall.portal.order.dto.OrderStatusCountRow> countByStatus(@Param("memberId") Long memberId);

    /**
     * 批量修改订单状态。expectStatus 非空时只在当前状态匹配时才改，
     * 用于避开「超时取消」与「并发支付」互相覆盖。
     */
    int updateOrderStatus(@Param("ids") List<Long> ids,@Param("status") Integer status,
                          @Param("expectStatus") Integer expectStatus);

    /**
     * 带 {@code lock_stock >= count} 守卫地释放单个 SKU 的锁定库存。
     * 返回 0 行 = 要释放的量根本不在这行上（后台改过库存、手工修过数据、SKU 被删、老数据遗留）。
     * 订单状态 CAS 已经保证「同一单不会释放两次」，所以这一行的守卫只挡账实不符 ——
     * 没有它时老写法会把 {@code lock_stock} 写成负数，而可卖量 = {@code stock - lock_stock}，负数等于凭空多出库存（超卖方向）。
     */
    int releaseSkuStockLock(@Param("skuId") Long skuId, @Param("count") Integer count);

    /**
     * 读取单个 SKU 的锁定库存现值。行不存在返回 {@code null} ——
     * 不能按 0 处理：「SKU 不存在」与「锁定量为 0」是两回事，后者是合法账面、前者必须拒。
     */
    Integer selectSkuLockStock(@Param("skuId") Long skuId);

    /**
     * 重算某 SKU 的在途量：该 SKU 名下「未支付且未删除」订单行的量之和。
     *
     * <p>谓词与 mall-admin 只读对账口 {@code PmsSkuStockDao.xml#selectStockAnomalies} 的派生表保持逐字一致
     * （{@code status=0 AND IFNULL(delete_status,0)=0}，按 {@code product_sku_id} 求和；秒杀单同样落
     * {@code oms_order}/{@code oms_order_item}，一并覆盖）。两处条件一旦分叉，「对账口报出的偏差」就和
     * 「写口算出的目标值」对不上 —— 修一次账面反而脏一次。
     */
    int selectSkuInflightQuantity(@Param("skuId") Long skuId);

    /**
     * 锁定账修复的回写：把 {@code lock_stock} 绝对值置为重算出的在途量，带两道守卫。
     * <ol>
     *   <li>{@code id NOT IN (98, 102)}：在 SQL 的 WHERE 里硬拒这两个 SKU —— 它们的负
     *       {@code lock_stock}（-24/-8）是改前无守卫 SQL 留下的一手证据，必须原样保留，任何写动作都不许洗掉。
     *       服务层的预检是给调用方看得懂的错误码，这一道是给以后其他调用路径兜底的，两层缺一不可。</li>
     *   <li>{@code IFNULL(lock_stock,0) = #{expectCurrent}}：CAS —— 只允许「从我刚读到的那一档」改出去。</li>
     * </ol>
     * 返回 0 行 = 行不存在 / 是证据行 / 账面已被别的手法动过，调用方不能当成功。
     */
    int casReconcileSkuLockStock(@Param("skuId") Long skuId, @Param("target") Integer target,
                                 @Param("expectCurrent") Integer expectCurrent);

    /**
     * 收货修复任务（{@code reconcile_receive_status}）的单行 CAS：锁定规则与任务注册表
     * {@code lock_rule} 声明一致，谓词与会员侧确认收货的条件更新同一形状。
     *
     * <p>返回 0 行 = 并发已被别的请求抢先或状态不符（订单已不是「已发货」），调用方按 409 拒，不当成功。
     */
    int casRepairReceiveStatus(@Param("orderId") Long orderId);

    /**
     * 自动确认收货候选（R3）：已发货、超过 {@code auto_confirm_day}、无在途售后（status IN (0,1)）。
     * 只返回订单 id；逐单 CAS 时会把售后排除再判一次，避免候选与更新之间的并发窗口。
     */
    List<Long> selectAutoConfirmCandidates(@Param("limit") int limit);

    /**
     * 自动确认收货单行 CAS（R3）：谓词与候选同源（status=2 + 未软删 + 无在途售后），
     * 0 行 = 并发已抢 / 状态不符 / 售后在途，调用方跳过该单不当失败。
     */
    int casAutoConfirmReceive(@Param("orderId") Long orderId);

    /**
     * 逐单库存偏差复算用的唯一一条读：这单的账面行 + 订单自身的状态两列。
     *
     * <p>{@code FROM oms_order LEFT JOIN oms_order_item} —— 驱动表是订单不是行，所以：
     * <b>零行 ⇔ 订单不存在</b>（交服务层报 404）；<b>有行但 {@code sku_id} 为 NULL ⇔ 订单没有商品行</b>
     * （另一种形状，不能和「不存在」混成一个结论）。
     */
    List<java.util.Map<String, Object>> selectOrderStockDeltaRows(@Param("orderId") Long orderId);
}
