package com.dev.mall.portal.order.dto;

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
     * 买家留言，对应 {@code oms_order.note varchar(500)} 列。
     * 长度按列上限 500 字符校验：超出直接拒绝，
     * 而不是让 MySQL 抛 1406 错误、以一条 500 响应暴露给调用方。
     */
    @Schema(title = "给商家留言（可空，最长 500 字）")
    private String note;
    /**
     * 订单来源，对应 {@code oms_order.source_type}（{@code 0=PC / 1=app}），后台已支持按来源筛单。
     *
     * <p>不传时后端保持默认值 1（app），既有调用方的行为不变；传了只接受 0/1，
     * 其他值直接拒绝，不做静默归类。
     */
    @Schema(title = "订单来源（可空：不传=app；只认 0=PC / 1=app）")
    private Integer sourceType;
}
