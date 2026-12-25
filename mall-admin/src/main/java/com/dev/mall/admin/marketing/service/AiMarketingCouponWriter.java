package com.dev.mall.admin.marketing.service;

import com.dev.mall.admin.marketing.dto.SmsCouponParam;
import com.dev.mall.admin.marketing.service.SmsCouponService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 营销券的落库入口，本身是一层薄封装。
 *
 * <p>折扣字段的校验与补写逻辑已下沉到 {@link SmsCouponDiscountWriter} 与
 * {@code SmsCouponServiceImpl.create}：后台表单建券（{@code SmsCouponController.create/update}）
 * 与 AI 营销落库走的是同一个 service 方法，共用一份校验才不会两处各写一遍、迟早漂移。
 * 本类现在只负责两件事：
 * <ol>
 *   <li>把整段收在一个事务里（{@code rollbackFor = Exception.class}）；</li>
 *   <li>把"影响行数为 0"也当失败抛出（控制器靠它转成 {@code code:500} 及错误原文）。</li>
 * </ol>
 */
@Component
public class AiMarketingCouponWriter {

    /**
     * 建券被拒时给运营的提示语：不能只说"失败"，要说清缺什么、该按哪份规范补什么。
     * 该文案的唯一维护处在 {@link SmsCouponDiscountWriter#NO_DISCOUNT_COLUMN_MESSAGE}（共享校验），
     * 本类只做转发，不单独再维护一份。
     */
    static final String NO_DISCOUNT_COLUMN_MESSAGE = SmsCouponDiscountWriter.NO_DISCOUNT_COLUMN_MESSAGE;

    @Autowired
    private SmsCouponService couponService;

    /**
     * 把 AI 生成的营销券写入库。
     *
     * <p>折扣字段的校验与补写在下游 {@code SmsCouponServiceImpl.create} 内完成；
     * 创建影响行数为 0 时视为失败并抛 {@link IllegalStateException}。
     */
    @Transactional(rollbackFor = Exception.class)
    public void write(SmsCouponParam param) {
        // 影响行数为 0 也算失败：抛出异常后控制器才能把它转成 code:500 返回，而不是静默成功
        int created = couponService.create(param);
        if (created <= 0) {
            throw new IllegalStateException("优惠券没落库成功（影响行数为 0）");
        }
    }
}
