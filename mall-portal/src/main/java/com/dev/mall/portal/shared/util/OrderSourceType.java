package com.dev.mall.portal.shared.util;

import com.dev.mall.common.exception.Asserts;

/**
 * 订单来源位（{@code oms_order.source_type}）的<strong>唯一归一实现</strong>。
 *
 * <p>三条规则集中写在这里，调用方不得各写一份：
 * <ul>
 *   <li><b>不传（null）保持历史默认 1</b> —— H5 与所有未改动的调用方行为逐字不变，这次改动只是补充来源信息；</li>
 *   <li>传了 0/1 以外的值就<strong>拒绝</strong>，不悄悄归成某一档 —— 值来源不明与来源标错是两种问题，后者更难排查；</li>
 *   <li>取值面与列注释一致：{@code 0->PC 订单；1->app 订单}。</li>
 * </ul>
 *
 * <p>与 {@code OmsPortalOrderServiceImpl#generateOrderSn} 有耦合：orderSn 的第 9~10 位就是这一列（{@code %02d}），
 * 所以 PC 单的编号平台位是 00。
 *
 * <p>抽成工具类的原因：这条规则原先只存在于普通下单链路的一个 private 方法里，
 * 秒杀建单（{@link com.dev.mall.portal.marketing.component.SeckillOrderWriter}）另写死了 {@code setSourceType(1)}，
 * 导致 PC/H5 发起的秒杀单在库里一律标成 app。
 * 修法是让所有建单链路共用这一份归一，而不是再给秒杀单写一套。
 */
public final class OrderSourceType {

    /** 历史默认值（也是列注释里的 `1->app订单`）。 */
    public static final int APP = 1;

    private OrderSourceType() {
    }

    /**
     * @param raw 客户端自报的来源位；{@code null} = 没传
     * @return 归一后的值（只可能是 0 或 1）
     * @throws com.dev.mall.common.exception.ApiException 传了 0/1 以外的值（该校验在任何写库操作之前执行）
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
