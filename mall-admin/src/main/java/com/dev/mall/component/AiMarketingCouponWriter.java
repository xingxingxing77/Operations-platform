package com.dev.mall.component;

import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.SmsCouponService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 营销券的落库口（批153 立；🔴 **批156 起它只是薄薄一层**）。
 *
 * <p>🔴 **守卫与折扣补写已下沉到 {@link SmsCouponDiscountWriter} + {@code SmsCouponServiceImpl.create}** ——
 * 理由是后台表单建券（{@code SmsCouponController.create/update}）与 AI 营销落库**走同一个 service 方法**，
 * 两处各写一遍迟早漂。本类现在只负责两件事：
 * <ol>
 *   <li>把整段收在一个事务里（{@code rollbackFor = Exception.class}）；</li>
 *   <li>把"影响行数 0"也当失败抛出去（控制器靠它转成 {@code code:500} + 原话）。</li>
 * </ol>
 * 背景与三条口径见纸面 {@code docs/backend/ai-marketing-discount-change-order.md} §8.2~§8.5。
 */
@Component
public class AiMarketingCouponWriter {

    /**
     * 拒绝对运营说的话：⛔ 不是"失败"两个字 —— 要说清缺什么、去执行哪一份件的哪一节。
     * 🔴 批156 起这句话的**唯一落点**在 {@link SmsCouponDiscountWriter#NO_DISCOUNT_COLUMN_MESSAGE}（共享守卫），
     * 本类只做转发，⛔ 不再各维护一份。
     */
    static final String NO_DISCOUNT_COLUMN_MESSAGE = SmsCouponDiscountWriter.NO_DISCOUNT_COLUMN_MESSAGE;

    @Autowired
    private SmsCouponService couponService;

    @Transactional(rollbackFor = Exception.class)
    public void write(SmsCouponParam param) {
        // 🔴 批156：折扣的**守卫与补写已下沉**到 `SmsCouponServiceImpl.create`（后台表单与 AI 落库走同一个方法）
        //    ⇒ 本类只剩"影响行数 0 也算失败"这一条（控制器靠它把失败变成 code:500 + 原话）
        int created = couponService.create(param);
        if (created <= 0) {
            throw new IllegalStateException("优惠券没落库成功（影响行数为 0）");
        }
    }
}
