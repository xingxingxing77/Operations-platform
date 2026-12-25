package com.dev.mall.admin.marketing.service;

import com.dev.mall.admin.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.model.SmsCoupon;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Collections;

/**
 * 折扣券落库的<b>共享守卫</b>：后台表单建券/改券（{@code SmsCouponController.create/update}）
 * 与 AI 营销落库（{@link AiMarketingCouponWriter}）两条链共用这一份实现，不再各写一遍。
 *
 * <p>为什么必须"先探列、再建券"：{@code sms_coupon.discount} 列<b>并非所有环境的库都已存在</b>，
 * 而建券走的是 MBG 固定列清单的 {@code insert}（不含这一列，也不能含——含了会让未迁移库上
 * 每一次建券都报 Unknown column）。因此折扣只能<b>另外补写</b>，且补写失败不能留下半成品：
 * 先把守卫排在 insert 之前（列不存在则当场拒绝、零写入），再在写完之后补该列
 * （失败即抛，由调用方的 {@code @Transactional} 回滚，不留 {@code amount=NULL, discount=NULL} 的空壳券）。
 */
@Component
public class SmsCouponDiscountWriter {

    /** 拒绝信息直接面向运营：不是"失败"两个字，要说清缺什么、该执行哪份变更文件的哪一节。 */
    public static final String NO_DISCOUNT_COLUMN_MESSAGE =
            "券表还没有 discount 列（sms_coupon.discount）⇒ 折扣券先别落库，请先执行 "
                    + "docs/backend/ai-marketing-discount-change-order.md §2 的 DDL";

    /**
     * 提示语要说到点上：不是"写失败"，而是"这张券已经是折扣券，你填的抵扣金额不会生效"。
     * 为什么不能静默清掉那一列：后台表单目前还不携带 discount 字段，"没传折扣"既可能是
     * "改回满减"也可能是"只是改个名字"，静默清掉会让折扣券被按名字编辑一次就悄悄变成满减券。
     */
    public static final String TWO_LEGGED_MESSAGE =
            "这张券已经在按折扣算钱（sms_coupon.discount 有值），不能再填抵扣金额：钱路只认折扣那一列，"
                    + "两个都有 ⇒ 抵扣金额会被静默忽略 = 账面上写着减 50、实际打八五折。"
                    + "要改回满减需要先有显式的「改为满减」语义（见 docs/backend/ai-marketing-discount-change-order.md §8.5）";

    @Autowired
    private SmsCouponDiscountDao smsCouponDiscountDao;

    /**
     * 建券/改券之前的前置守卫，调用方必须把它排在 {@code insert}/{@code updateByPrimaryKey} 之前。
     * 只有折扣券（{@code discount != null}）才需要它；满减券直接放行，不多发一条 SQL。
     */
    public void assertColumnReady(BigDecimal discount) {
        if (discount != null && smsCouponDiscountDao.countDiscountColumn() == 0) {
            throw new IllegalStateException(NO_DISCOUNT_COLUMN_MESSAGE);
        }
    }

    /**
     * "一张券只能一种优惠类型"守卫，同样必须排在 {@code insert}/{@code updateByPrimaryKey} 之前。
     *
     * <p>防的是"两条腿"的券。不变量"折扣券 {@code amount=NULL}、满减券 {@code discount=NULL}"
     * 由统一的建券 builder 建立，但改券这条路没有人守：{@code update} 走固定列清单的
     * {@code updateByPrimaryKey}（它无条件写 {@code amount}），而折扣补写只在"传了折扣时"才动那一列，
     * 给一张折扣券填上抵扣金额，结果是 {@code amount=50 且 discount=8.50} 同时成立。
     * 计算优惠时 {@code couponBenefit} 优先认 discount，而后台读口又不返回 discount
     * （该列不在 {@code Base_Column_List} 里），界面显示"减 50"、实际按八五折算，
     * 静默算错钱且不报任何错。
     *
     * <p>规则（是上述不变量的另一半，不是新规则）：
     * <ul>
     *   <li>{@code amount} 为空或 ≤0 ⇒ 放行且不多发一条 SQL。≤0 不算"声明满减"：0 元券没有抵扣意义，
     *       而表单把空字段回传成 0 是常态，这一格不收就会把"改个名字"误拦成两条腿。</li>
     *   <li>{@code amount > 0} 且这次又传了 {@code discount} ⇒ 调用方自己就要两条腿，当场拒绝（零 SQL）。</li>
     *   <li>{@code amount > 0} 且没传 {@code discount} ⇒ 需要查库里现值：建券（{@code id == null}）的新行折扣恒
     *       为 NULL，不可能有腿 ⇒ 放行；未迁移库上这一列压根不存在，现值不可能是折扣券、也不能去引用它 ⇒ 放行。</li>
     * </ul>
     *
     * @param id       改券时传那张券的 id（要查现值）；建券传 {@code null}
     * @param amount   这次要落进 {@code amount} 的抵扣金额
     * @param discount 这次要落进 {@code discount} 的折扣
     */
    public void assertSingleKind(Long id, BigDecimal amount, BigDecimal discount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        if (discount != null) {
            throw new IllegalStateException(TWO_LEGGED_MESSAGE);
        }
        if (id == null || smsCouponDiscountDao.countDiscountColumn() == 0) {
            return;
        }
        for (SmsCoupon row : smsCouponDiscountDao.selectDiscounts(Collections.singletonList(id))) {
            if (row.getDiscount() != null) {
                throw new IllegalStateException(TWO_LEGGED_MESSAGE);
            }
        }
    }

    /**
     * 券写完之后把折扣补进那一列（调用方保证"列已探明存在"；未迁移库上直接返回，一次都不引用该列）。
     * 补写影响行数为 0 时抛异常，由外层事务回滚，不留半成品。
     */
    public void applyAfterWrite(Long couponId, BigDecimal discount) {
        if (discount == null) {
            return;
        }
        if (smsCouponDiscountDao.countDiscountColumn() == 0) {
            return;
        }
        int updated = smsCouponDiscountDao.updateDiscount(couponId, discount);
        if (updated <= 0) {
            throw new IllegalStateException("折扣没写进券（影响行数为 0）");
        }
    }
}
