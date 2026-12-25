package com.dev.mall.portal.order.dto;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;

import java.util.List;

/**
 * 订单金额试算的共用产物：摊派好优惠金额的订单项，加上一个已填充金额字段的订单对象。
 *
 * <p>这里的 {@code OmsOrder} <b>只带金额与券/积分字段</b>，收货人、订单号、状态、时间戳等都还没填
 * ——那些字段只有下单路径才会填，试算阶段不需要。因此该订单对象只能用来读金额，不能直接写入数据库。
 */
public record ComputedOrder(List<OmsOrderItem> orderItemList, OmsOrder order,
                            List<SettlementMerchantGroup> merchantGroups,
                            com.dev.mall.portal.order.service.OrderSplitService.SplitPlan splitPlan) {
}
