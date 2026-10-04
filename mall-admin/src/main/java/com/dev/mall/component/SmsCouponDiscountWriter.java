package com.dev.mall.component;

import com.dev.mall.dao.SmsCouponDiscountDao;
import com.dev.mall.model.SmsCoupon;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Collections;

/**
 * 批156 · 折扣券落库的**共享守卫**（把批153 写在 AI 专用 writer 里的那套下沉到券服务层 ⇒
 * **后台表单建券**（{@code SmsCouponController.create/update}）与 **AI 营销落库**（{@link AiMarketingCouponWriter}）
 * 两条链共用同一份实现，⛔ 不再各写一遍）。
 *
 * <p>🔴 为什么必须"先探列、再建券"：{@code sms_coupon.discount} **不是所有库都有**（变更单 §2 的 DDL 只在云机 dev 库执行过），
 * 而建券走的是 MBG **固定列清单**的 {@code insert}（**不含**这一列，⛔ 也不能含 —— 那会让未迁移库上每一次建券都 `Unknown column`）。
 * ⇒ 折扣只能**另外补写**，而补写失败**不能留下半成品**：先把守卫排在 insert 之前（列不在 ⇒ 当场拒、零新增），
 * 再在写完之后补那一列（失败即抛 ⇒ 由 {@code @Transactional} 回滚，不留 {@code amount=NULL, discount=NULL} 的空壳券）。
 */
@Component
public class SmsCouponDiscountWriter {

    /** 拒绝对运营说的话：⛔ 不是"失败"两个字 —— 要说清缺什么、去执行哪一份件的哪一节。 */
    public static final String NO_DISCOUNT_COLUMN_MESSAGE =
            "券表还没有 discount 列（sms_coupon.discount）⇒ 折扣券先别落库，请先执行 "
                    + "docs/backend/ai-marketing-discount-change-order.md §2 的 DDL";

    /**
     * 批158 · 第二句要点对面说的话：不是"写失败"，是"这张券已经是折扣券，你填的抵扣金额不会生效"。
     * 🔴 为什么不能静默清掉那一列：后台表单眼下**还不携带** discount 字段（跨仓件），"没传折扣"既可能是
     * "改回满减"也可能是"只是改个名字"⇒ 静默清 = 把折扣券按名字编辑一次就悄悄变成满减券。
     */
    public static final String TWO_LEGGED_MESSAGE =
            "这张券已经在按折扣算钱（sms_coupon.discount 有值），不能再填抵扣金额：钱路只认折扣那一列，"
                    + "两个都有 ⇒ 抵扣金额会被静默忽略 = 账面上写着减 50、实际打八五折。"
                    + "要改回满减需要先有显式的「改为满减」语义（见 docs/backend/ai-marketing-discount-change-order.md §8.5）";

    @Autowired
    private SmsCouponDiscountDao smsCouponDiscountDao;

    /**
     * 建券/改券**之前**的前置守卫（⛔ 必须排在 `insert`/`updateByPrimaryKey` 之前调用）。
     * 只有折扣券（{@code discount != null}）才需要它；满减券直接放行，一行 SQL 都不多发。
     */
    public void assertColumnReady(BigDecimal discount) {
        if (discount != null && smsCouponDiscountDao.countDiscountColumn() == 0) {
            throw new IllegalStateException(NO_DISCOUNT_COLUMN_MESSAGE);
        }
    }

    /**
     * 批158 · 「一张券只能一种类型」守卫（⛔ 同样必须排在 `insert`/`updateByPrimaryKey` 之前）。
     *
     * <p>🔴 治的是「两条腿」的券：不变量「折扣券 {@code amount=NULL}、满减券 {@code discount=NULL}」由批153 的
     * builder 建立，但**改券这条路没人守** —— {@code update} 走的是固定列清单的 {@code updateByPrimaryKey}
     * （它无条件写 {@code amount}），而批156 的补写只在「传了折扣时」才动那一列 ⇒ 给一张折扣券填上抵扣金额，
     * 结果是 {@code amount=50 且 discount=8.50} 同时成立。钱路 {@code couponBenefit} **优先认 discount**，
     * 而后台读口又不回 {@code discount}（这一列不在 {@code Base_Column_List} 里）⇒ 界面显示"减 50"、实际按八五折算，
     * **静默算错钱且不报任何错**。
     *
     * <p>口径（⛔ 不是新发明，是批153 那条不变量的另一半）：
     * <ul>
     *   <li>{@code amount} 为空或 ≤0 ⇒ 放行且**一行 SQL 都不多发**。≤0 不算"声明满减"：0 元券没有抵扣意义，
     *       而表单把空字段回传成 0 是常态 ⇒ 这一格不收就会把"改个名字"误拦成两条腿。</li>
     *   <li>{@code amount > 0} 且这次又传了 {@code discount} ⇒ 调用方自己就要两条腿，当场拒（零 SQL）。</li>
     *   <li>{@code amount > 0} 且没传 {@code discount} ⇒ 得问库里现值：建券（{@code id == null}）的新行折扣恒 NULL，
     *       不可能有腿 ⇒ 放行；未迁移库上这一列压根不在 ⇒ 现值不可能是折扣券，⛔ 也不许去引用它，放行。</li>
     * </ul>
     *
     * @param id       改券时传那张券的 id（要问现值）；建券传 {@code null}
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
     * 券写完之后把折扣补进那一列（调用方保证"列已探明存在"；未迁移库上直接返回，**一次都不引用该列**）。
     * 影响行数 0 ⇒ 抛（由外层事务回滚，⛔ 不留半成品）。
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
