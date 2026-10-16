package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 会员领券时的库存（剩余张数）原子扣减
 */
public interface PortalCouponDao {
    /**
     * 带守卫地扣减一张优惠券名额。
     * 返回 0 表示已被别人领完或已过期/未到领取时间，调用方必须失败而不是继续写领取历史。
     */
    int decreaseCount(@Param("couponId") Long couponId);

    /**
     * 「还有剩余限领额度才插入」的原子领取记录，perLimit 为 null 表示不限领。
     * 返回 0 表示该会员在此券上的已领张数达到 perLimit（限领判定与写入同一条语句完成，
     * 不需要给 sms_coupon_history 加唯一约束 —— 那张表的 perLimit 可以大于 1，唯一约束会改坏正常业务）。
     */
    int insertHistoryIfQuotaLeft(@Param("couponId") Long couponId,
                                 @Param("memberId") Long memberId,
                                 @Param("couponCode") String couponCode,
                                 @Param("memberNickname") String memberNickname,
                                 @Param("perLimit") Integer perLimit);

    /**
     * 会员自助注销（P-35）：回退一张随号删除的领取记录所占的券名额。
     * 每删一条 {@code sms_coupon_history} 调一次 ⇒ {@code receive_count} 与 {@code count} 各 -1。
     *
     * <p>🔴 带状态守卫：用 {@code GREATEST(..., 0)} 夹逼，<b>绝不把计数减成负数</b>；
     * 两列都已为 0 的行不写（{@code WHERE} 守卫）。返回受影响行数供审计。
     */
    int rollbackCountsOnHistoryDelete(@Param("couponId") Long couponId);

    /**
     * 批176 · **退款成功时把这张券还回去**（用户 10-05 裁决「退款要退券」）。
     *
     * <p>🔴 与取消那支的写法**故意不同**：这里的条件只有 {@code order_id + use_status = 1}，
     * 按**订单**精确命中 —— 取消链那支是拿 {@code (member_id, coupon_id, use_status)} 取 {@code get(0)}（`OmsPortalOrderServiceImpl:824`），
     * 同一张券在一次领取里被拆成多行（{@code per_limit > 1}）时会误清"另一张正在用的行"。
     *
     * <p>🔴 天然幂等：第二次调用时那一行的 {@code use_status} 已经是 0 ⇒ 条件更新影响 0 行，
     * 重复回调/重发不会造成任何变化（判据里有一格专门钉它）。
     *
     * @return 实际改动的行数（0 = 这一单本来没用券，或已经退过了）
     */
    int returnUsedCouponByOrder(@Param("orderId") Long orderId);

    /**
     * MO-D104-3c：读一张券模板的额度账面两列（{@code count}=剩余名额、{@code receive_count}=已领取数）。
     * 行不存在返回 {@code null}（⛔ 不能按 0 处理：「模板不存在」与「名额为 0」是两回事）。
     */
    java.util.Map<String, Object> selectCouponQuotaBook(@Param("couponId") Long couponId);

    /**
     * MO-D104-3c：额度的**真源** = 这张券实际领出去几条。
     *
     * <p>🔴 必须数 {@code sms_coupon_history} 的行，⛔ 不许拿账面的 {@code receive_count} 当真源 ——
     * 用账面自己复算账面，任何偏差都恒等于 0，那枚「复算口」就是假的。
     */
    int countCouponHistoryByCoupon(@Param("couponId") Long couponId);

    /**
     * MO-D104-3c：守恒回写（补发/回收同一枚口，方向由 {@code nextCount} 与 {@code nextReceive} 的差决定）。
     *
     * <p>三条守卫都在 SQL 里，⛔ 不许只留服务层那半：
     * <ol>
     *   <li>{@code COALESCE(count,0)=#{expectCount} AND COALESCE(receive_count,0)=#{expectReceive}}：CAS ——
     *       只允许「从我刚读到的那一档」改出去，中间被人领过/退过就 0 行；</li>
     *   <li>{@code #{nextCount} >= 0}：回收的名额不许把剩余打成负数（可卖量负数=凭空多出发券口子，
     *       与 {@code rollbackCountsOnHistoryDelete} 的 {@code GREATEST} 夹逼同口径）；</li>
     *   <li>两列**同笔**写 ⇒ {@code count + receive_count} 恒定，这就是注册表 {@code verifier} 要的「额度守恒」。</li>
     * </ol>
     * 返回 0 行 = 模板不存在 / 现值已变 / 会被写成负数，调用方⛔ 不许当成功。
     */
    int casReconcileCouponQuota(@Param("couponId") Long couponId,
                                @Param("expectCount") Integer expectCount,
                                @Param("expectReceive") Integer expectReceive,
                                @Param("nextCount") Integer nextCount,
                                @Param("nextReceive") Integer nextReceive);
}
