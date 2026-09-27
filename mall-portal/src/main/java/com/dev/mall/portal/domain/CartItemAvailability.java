package com.dev.mall.portal.domain;

/**
 * P-22-b：购物车这一行到底能不能买。
 *
 * <p>{@code promotionMessage} 说的是「促销怎么算的」（无优惠/单品促销/满减…），算不出来的行才顺带写了句人话，
 * 所以它**不能**当分区的依据 —— 前端要看这个枚举。判定优先级（先判的赢）：
 * 商品在不在 {@code > } 删了没 {@code > } 下架没 {@code > } 规格还在不在 {@code > } 库存够不够。
 *
 * <p>🔴 两条例子外的规矩：
 * ① 状态来自 {@code PortalProductDao.xml#getPromotionProductList} 新带出来的 {@code publish_status}/{@code delete_status} 两列，
 *    <b>读不到（null）就不下结论</b>，宁可回 {@link #AVAILABLE} 也不许凭 null 判成失效（批31 那条「realStock 是 null 不是 0，不许渲染成无货」同一个道理）；
 * ② 规格这一档沿用批31 的裁决：只有按 SKU 定价算优惠的促销类型（1/3/4）才有资格被判 {@link #SKU_GONE}，
 *    无优惠（0）的 SPU 级行本来就容得下没规格，别给它扣帽子。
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
     * 只给<b>服务端错误文案</b>用（P-31 的下单闸门要点名"哪一行为什么不能买"）。
     * 🔴 接口响应里回的是枚举名，前端自己出话（前端仓 `mall-agent-web` 的 `src/utils/cart-state.ts`）——
     * 这句话改了不影响前端，反之前端改措辞也不必发版后端。
     */
    private final String reason;

    CartItemAvailability(String reason) {
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }
}
