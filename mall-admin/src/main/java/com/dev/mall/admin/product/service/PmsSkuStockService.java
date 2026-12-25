package com.dev.mall.admin.product.service;

import com.dev.mall.admin.inventory.dto.StockAnomalyRow;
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
     * 只读对账：列出库存账面异常的 SKU 行（{@code lock_stock<0}，或可售量 {@code stock-lock_stock<0}）。
     * 本服务刻意<b>没有</b>配套的「修改锁定库存」写接口：锁定库存只由下单/支付/取消链路变更。
     */
    List<StockAnomalyRow> anomalies(int limit);

    /**
     * 显式删除商品下的单条 SKU。
     *
     * <p>存在原因：{@code /product/update/{id}} 的更新语义是「提交内容里没带的那类 SKU 不动」，
     * 因此后台提交时少一行 SKU 不再等于删除；删除单条规格需要这样一个明确的入口。
     * 它与「少提交不删」是两条并存的路径，互不覆盖。
     *
     * <p>只删除点名的那一行：不修改 {@code pms_product} 的任何数据、不级联兄弟 SKU 行，
     * 也不提供修改 {@code lock_stock} 的途径。
     */
    int deleteSku(Long pid, Long skuId);
}
