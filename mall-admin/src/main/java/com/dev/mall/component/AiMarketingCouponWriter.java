package com.dev.mall.component;

import com.dev.mall.dao.SmsCouponDiscountDao;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.SmsCouponService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 批153 · AI 营销券的**守卫式写口**（纸面 {@code docs/backend/ai-marketing-discount-change-order.md} §8.2 甲案）。
 *
 * <p>🔴 为什么要有这一层：admin 建券走的是 MBG 的 **固定列清单** {@code insert}
 * （{@code SmsCouponServiceImpl:42}）＝**无条件引用**列，而 {@code sms_coupon.discount} 不是所有库都有
 * ⇒ 折扣**不能靠那条 insert 落**（同步生成件也不会让它落进去，只会静默丢掉）。这里的做法：
 * <ol>
 *   <li>**先探列**（{@link SmsCouponDiscountDao#countDiscountColumn()}，查 {@code information_schema}，
 *       不引用该列 ⇒ 未迁移库上安全）；列不在 ⇒ **在建券之前**抛，一行业务数据都不留
 *       （⛔ 不许建出一张 {@code amount=NULL, discount=NULL} 的空壳券）；</li>
 *   <li>再走**既有** {@code couponService.create}（满减券的行为**逐字不变**）；</li>
 *   <li>只有折扣券才补写那一列（{@link SmsCouponDiscountDao#updateDiscount}），影响行数 0 也抛。</li>
 * </ol>
 * 🔴 **整段是一个事务**（{@code rollbackFor = Exception.class}）⇒ 第 3 步失败不会留半成品。
 */
@Component
public class AiMarketingCouponWriter {

    /** 拒绝对运营说的话：⛔ 不是"失败"两个字 —— 要说清缺什么、去执行哪一份件的哪一节。 */
    static final String NO_DISCOUNT_COLUMN_MESSAGE =
            "券表还没有 discount 列（sms_coupon.discount）⇒ 折扣券先别落库，请先执行 "
                    + "docs/backend/ai-marketing-discount-change-order.md §2 的 DDL";

    @Autowired
    private SmsCouponService couponService;
    @Autowired
    private SmsCouponDiscountDao smsCouponDiscountDao;

    @Transactional(rollbackFor = Exception.class)
    public void write(SmsCouponParam param) {
        boolean discountCoupon = param.getDiscount() != null;
        if (discountCoupon && smsCouponDiscountDao.countDiscountColumn() == 0) {
            throw new IllegalStateException(NO_DISCOUNT_COLUMN_MESSAGE);
        }
        int created = couponService.create(param);
        if (created <= 0) {
            throw new IllegalStateException("优惠券没落库成功（影响行数为 0）");
        }
        if (discountCoupon) {
            int updated = smsCouponDiscountDao.updateDiscount(param.getId(), param.getDiscount());
            if (updated <= 0) {
                throw new IllegalStateException("折扣没写进券（影响行数为 0）");
            }
        }
    }
}
