package com.dev.mall.portal.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * 生成订单时传入的参数
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class OrderParam {
    @Schema(title = "收货地址ID")
    private Long memberReceiveAddressId;
    @Schema(title = "优惠券ID")
    private Long couponId;
    @Schema(title = "使用的积分数")
    private Integer useIntegration;
    @Schema(title = "支付方式")
    private Integer payType;
    @Schema(title = "被选中的购物车商品ID")
    private List<Long> cartIds;
    /**
     * 批30 N-5：买家留言。列已存在（{@code oms_order.note varchar(500)}，{@code document/sql/mall.sql:480}），
     * 改前 {@code grep setNote} 在下单实现里 0 命中 ⇒ 输入框只能隐藏。
     * 长度按<b>列的 500 字符</b>卡：超了直接拒，而不是让 MySQL 报 1406 变成一条 500。
     */
    @Schema(title = "给商家留言（可空，最长 500 字）")
    private String note;
}
