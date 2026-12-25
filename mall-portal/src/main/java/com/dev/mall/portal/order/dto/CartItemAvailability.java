package com.dev.mall.portal.order.dto;

/**
 * 购物车一行商品当前能否购买。
 *
 * <p>{@code promotionMessage} 描述的是促销如何计算（无优惠/单品促销/满减…），只有算不出的行才附带一句
 * 人话说明，所以它<b>不能</b>当作可买性的判别依据——前端依据的是本枚举。判定优先级（先判的赢）：
 * 商品存在 > 未删除 > 未下架 > 规格还在 > 库存充足。
 *
 * <p>两条对所有判定生效的规矩：
 * ① 状态来自 {@code PortalProductDao.xml#getPromotionProductList} 带出的 {@code publish_status}/{@code delete_status}
 *    两列，<b>读不到（null）就不下结论</b>：宁可返回 {@link #AVAILABLE}，也不凭 null 判成失效
 *    （同理，真实库存为 null 表示没查到，不能当成 0 渲染成无货）；
 * ② 只有按 SKU 定价计算优惠的促销类型（1/3/4）才可能被判成 {@link #SKU_GONE}；无优惠（0）的行是
 *    SPU 级的，本来就允许没有对应规格，不能因缺规格判失效。
 */
public enum CartItemAvailability {
    /** 正常可买 */
    AVAILABLE("可以购买"),
    /** 商品查不到（硬删或 {@code product_id} 悬空）、或后台已删除（{@code delete_status=1}） */
    PRODUCT_GONE("商品已失效或已被删除"),
    /** 商品已下架（{@code publish_status=0}） */
    PRODUCT_OFF_SHELF("商品已下架"),
    /** 规格已变更或被删（这行指向的 sku 在该商品下找不到） */
    SKU_GONE("商品规格已变更"),
    /** 库存不足（真实库存 = 库存 − 锁定，小于这一行的数量） */
    STOCK_SHORT("库存不足");

    /**
     * 仅供服务端错误文案使用（下单校验失败时需要说明哪一行、因为什么不能买）。
     * 接口响应里返回的是枚举名，展示文案由前端自行生成；因此这句话的改动不影响前端，反之亦然。
     */
    private final String reason;

    CartItemAvailability(String reason) {
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }
}
