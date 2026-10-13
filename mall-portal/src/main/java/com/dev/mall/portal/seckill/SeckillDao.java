package com.dev.mall.portal.seckill;

import com.dev.mall.portal.seckill.dto.SeckillGoods;
import com.dev.mall.portal.seckill.dto.SeckillPurchase;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 秒杀链路的自建 SQL。刻意不复用普通下单的 select-then-update 锁库存写法，
 * 也不改动普通路径的任何 SQL（回归面控制）。
 */
public interface SeckillDao {

    SeckillGoods selectGoods(@Param("seckillGoodsId") Long seckillGoodsId);

    List<SeckillGoods> selectGoodsBySession(@Param("promotionId") Long promotionId,
                                            @Param("sessionId") Long sessionId);

    /**
     * 原子占用库存：可售量 = stock - lock_stock，与普通下单/支付扣减的语义一致
     */
    int lockSeckillStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    int releaseSeckillStock(@Param("skuId") Long skuId, @Param("count") Integer count);

    int insertPurchase(SeckillPurchase purchase);

    int bindPurchaseOrder(@Param("id") Long id, @Param("orderId") Long orderId, @Param("orderSn") String orderSn);

    /**
     * 某会员在某场次某商品上**仍占位**的那条购买记录（{@code cancelled = 0}）。
     * 甲档（{@code T-19}）：超时取消过的行不再算占位 ⇒ 取消后重买时这里查不到旧行，抢购入口据此放行；
     * 已有占位行时返回它，入口照旧回 {@code LIMITED} 并回显原单。
     */
    SeckillPurchase selectPurchase(@Param("memberId") Long memberId,
                                   @Param("sessionId") Long sessionId,
                                   @Param("productId") Long productId);

    SeckillPurchase selectPurchaseByOrder(@Param("orderId") Long orderId);

    /**
     * 已占用件数：必须排除已取消单，否则与消费端的库存回补重复扣减
     */
    int countOccupied(@Param("sessionId") Long sessionId, @Param("productId") Long productId);

    /**
     * 本场该商品的活动额度上限（{@code flash_promotion_count}）。
     * 消费端回补与钳位都要用它做 CAS 的上界；关联行已被删掉时返回 null，调用方跳过回补交给校对。
     */
    Integer selectQuotaCeiling(@Param("sessionId") Long sessionId, @Param("productId") Long productId);

    /**
     * 条件关闭：只有仍为待付款(status=0)的单才会被关掉
     */
    int cancelSeckillOrder(@Param("orderId") Long orderId);

    /**
     * 兜底扫描：延迟消息投递失败（例如 MQ 当时不可用）时，这些单不会被任何消息触发取消。
     * 直接复用消费端同一套幂等逻辑补处理。
     */
    List<SeckillCancelMessage> selectUnpaidExpired(@Param("overtimeMs") long overtimeMs);

    /**
     * 消费端幂等闸门：只有第一次能把 cancelled 从 0 改成 1。
     * 🔴 批348：按 (member_id, idempotency_key) 定位 —— 唯一键绑会员后，跨账号可能共用同一枚键值，
     * 只按键去定位会把别人那行一起置成 cancelled（占用释放 + 重买空间凭空出现）。
     */
    int markCancelled(@Param("memberId") Long memberId, @Param("idempotencyKey") String idempotencyKey);
}
