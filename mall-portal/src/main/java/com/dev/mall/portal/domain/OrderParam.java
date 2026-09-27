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
    /**
     * 批55 P-18：订单来源。列与语义都是现成的（{@code oms_order.source_type}，{@code 0->PC / 1->app}），
     * 后台也早就有按来源筛单的下拉（{@code mall-admin/.../OmsOrderQueryParam.java:22} + {@code OmsOrderDao.xml:21}、
     * {@code mall-admin-web/.../oms/order/index.vue:100}）——但 portal 一直写死 1，那个下拉选「PC订单」永远空。
     * 🔴 <b>不传 = 保持 1</b>：H5 与任何没改的调用方行为逐字不变（这条改动只加信息，不改既有语义）；
     * 传了只认 0/1，别的值直接拒而不是悄悄归成某一档（数据分不清就回到改前的病）。
     */
    @Schema(title = "订单来源（可空：不传=app；只认 0=PC / 1=app）")
    private Integer sourceType;
}
