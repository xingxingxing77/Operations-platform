package com.dev.mall.portal.domain;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;

import java.util.List;

/**
 * 共用计算段的产物（批30 N-6）：摊派后的订单项 + 已装好金额字段的订单壳子。
 *
 * <p>⚪ 这里的 {@code OmsOrder} <b>只带金额与券/积分</b>，收货人、订单号、状态、时间戳等都还没填
 * ——那是下单路径独有的（试算不该也不需要）。所以它不能直接 insert，只能读金额。
 */
public record ComputedOrder(List<OmsOrderItem> orderItemList, OmsOrder order) {
}
