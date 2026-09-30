package com.dev.mall.portal.util;

import com.dev.mall.common.exception.Asserts;

/**
 * 订单来源位（{@code oms_order.source_type}）的**唯一归一实现**（口径出自 D67 / 批55 的 P-18）。
 *
 * <p>三条口径写死在这里，⛔ 别在调用方各写一份：
 * <ul>
 *   <li><b>不传（null）保持历史默认 1</b> ⇒ H5 与任何没改的调用方行为逐字不变，这条改动只加信息；</li>
 *   <li>🔴 传了别的值就**拒**，不悄悄归成某一档 ——「分不清」和「分错」是两种病，后者更难查；</li>
 *   <li>列注释口径即取值面：{@code 0->PC 订单；1->app 订单}。</li>
 * </ul>
 *
 * <p>与 {@code OmsPortalOrderServiceImpl#generateOrderSn} 有耦合：orderSn 的第 9~10 位就是这一列（{@code %02d}），
 * 所以 PC 单的编号平台位是 00。
 *
 * <p>🔴 <b>抽出来的原因（P-18b，2026-09-30）</b>：这条规则原先只活在普通下单那条链里（private 方法），
 * 秒杀建单（{@link com.dev.mall.portal.seckill.SeckillOrderWriter}）另写死了 {@code setSourceType(1)} ——
 * 于是 PC/H5 抢的单在库里一律标成 app。
 * ⛔ 修法是**让它用同一份**，不是给秒杀再写一套归一。
 */
public final class OrderSourceType {

    /** 历史默认值（也是列注释里的 `1->app订单`）。 */
    public static final int APP = 1;

    private OrderSourceType() {
    }

    /**
     * @param raw 客户端自报的来源位；{@code null} = 没传
     * @return 归一后的值（只可能是 0 或 1）
     * @throws com.dev.mall.common.exception.ApiException 传了 0/1 以外的值（守卫排在任何写之前）
     */
    public static Integer normalize(Integer raw) {
        if (raw == null) {
            return APP;
        }
        if (raw != 0 && raw != APP) {
            Asserts.fail("订单来源只能是 0（PC）或 1（app）");
        }
        return raw;
    }
}
