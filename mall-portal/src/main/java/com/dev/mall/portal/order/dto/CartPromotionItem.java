package com.dev.mall.portal.order.dto;

import com.dev.mall.model.OmsCartItem;

import java.math.BigDecimal;

/**
 * 购物车中促销信息的封装：在 {@link OmsCartItem} 之上补充促销文案、优惠金额、真实库存、
 * 赠送积分/成长值与可购性等派生字段，供购物车列表展示与下单判断使用。
 */
public class CartPromotionItem extends OmsCartItem{
    //促销活动信息
    private String promotionMessage;
    //促销活动减去的金额，针对每个商品
    private BigDecimal reduceAmount;
    //商品的真实库存（剩余库存-锁定库存）
    private Integer realStock;
    //购买商品赠送积分
    private Integer integration;
    //购买商品赠送成长值
    private Integer growth;
    //这一行能不能买（前端按它分区；promotionMessage 只管促销文案，两者不是一回事）
    private CartItemAvailability availability;

    public CartItemAvailability getAvailability() {
        return availability;
    }

    public void setAvailability(CartItemAvailability availability) {
        this.availability = availability;
    }

    public String getPromotionMessage() {
        return promotionMessage;
    }

    public void setPromotionMessage(String promotionMessage) {
        this.promotionMessage = promotionMessage;
    }

    public BigDecimal getReduceAmount() {
        return reduceAmount;
    }

    public void setReduceAmount(BigDecimal reduceAmount) {
        this.reduceAmount = reduceAmount;
    }

    public Integer getRealStock() {
        return realStock;
    }

    public void setRealStock(Integer realStock) {
        this.realStock = realStock;
    }

    public Integer getIntegration() {
        return integration;
    }

    public void setIntegration(Integer integration) {
        this.integration = integration;
    }

    public Integer getGrowth() {
        return growth;
    }

    public void setGrowth(Integer growth) {
        this.growth = growth;
    }
}
