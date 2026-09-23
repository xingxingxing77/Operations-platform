package com.dev.mall.service;

import com.dev.mall.dto.StockAnomalyRow;
import com.dev.mall.model.PmsSkuStock;

import java.util.List;

/**
 * sku商品库存管理Service
 */
public interface PmsSkuStockService {
    /**
     * 根据产品id和skuCode模糊搜索
     */
    List<PmsSkuStock> getList(Long pid, String keyword);

    /**
     * 批量更新商品库存信息
     */
    int update(Long pid, List<PmsSkuStock> skuStockList);

    /**
     * 只读对账：列出账面已坏的 SKU 行（{@code lock_stock<0} 或可售量 {@code stock-lock_stock<0}）。
     * 🔴 本服务刻意<b>没有</b>配套的"改锁定库存"写接口 —— 锁定量只由下单/支付/取消链路持有（批15 拍板 #5）。
     */
    List<StockAnomalyRow> anomalies(int limit);
}
