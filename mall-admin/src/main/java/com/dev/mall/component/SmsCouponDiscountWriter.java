package com.dev.mall.component;

import com.dev.mall.dao.SmsCouponDiscountDao;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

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
