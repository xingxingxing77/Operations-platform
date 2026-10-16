package com.dev.mall.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * {@code lock_stock} 只读对账的一行（批15 拍板 #5）。
 *
 * <p>口径：可售量 = {@code stock - lock_stock} ⇒ {@code lock_stock} 为负、或可售量为负，都说明账面已经坏了
 * （种子库里 sku 98 = {@code -24}、sku 102 = {@code -8} 就是 T-24/T-31 改前那版无守卫 SQL 留下的一手证据）。
 * 这个 DTO 只用来<b>让人看见</b>：后台不因此拿到「直接改锁定库存」的能力，锁定量只由下单/支付/取消链路动。
 */
@Getter
@Setter
public class StockAnomalyRow {
    @Schema(title = "SKU id")
    private Long skuId;
    @Schema(title = "商品 id")
    private Long productId;
    @Schema(title = "SKU 编码")
    private String skuCode;
    @Schema(title = "库存")
    private Integer stock;
    @Schema(title = "锁定库存")
    private Integer lockStock;
    @Schema(title = "可售量 = stock - lock_stock")
    private Integer sellable;
    @Schema(title = "Σ在途 = 该 SKU 名下未支付未取消（status=0 且 delete_status=0）的订单行量之和（MO-M11-6a）")
    private Integer inflight;
    @Schema(title = "异常种类：negative_lock / negative_sellable / lock_drift，多种都中就逗号拼接")
    private String anomaly;
}
