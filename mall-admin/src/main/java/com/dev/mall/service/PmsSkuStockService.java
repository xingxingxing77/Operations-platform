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

    /**
     * 显式删除商品下的单条 SKU（批22）。
     *
     * <p>为什么要有这条：批15 把 {@code /product/update/{id}} 收窄成「payload 里没带的那一类不碰」之后，
     * 后台「提交里少一行 SKU」不再等于删除，于是**删一条规格**这件事失去了入口 —— 本方法就是那个被补上的
     * 「明确说删」通道，与批15 的「少提交不删」是两条并存的路，不互相覆盖。
     *
     * <p>只删点名的那一行：不改 {@code pms_product} 的任何账面、不级联兄弟行、也不给 {@code lock_stock}
     * 留改写口子（拍板 #5 照旧）。
     */
    int deleteSku(Long pid, Long skuId);
}
