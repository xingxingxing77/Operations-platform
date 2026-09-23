package com.dev.mall.dao;

import com.dev.mall.dto.StockAnomalyRow;
import com.dev.mall.model.PmsSkuStock;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 自定义商品SKU管理Dao
 */
public interface PmsSkuStockDao {
    /**
     * 批量插入操作
     */
    int insertList(@Param("list")List<PmsSkuStock> skuStockList);

    /**
     * 按主键批量更新 SKU 的可编辑字段（不存在则按提交的主键插入）。
     * 不会重写 lock_stock / promotion_price。
     */
    int updateList(@Param("list") List<PmsSkuStock> skuStockList);

    /**
     * 只读对账：列出账面已坏的 SKU 行（{@code lock_stock < 0} 或可售量 {@code stock - lock_stock < 0}）。
     * 🔴 本仓库刻意<b>不提供</b>「后台直接改锁定库存」的写入口 —— 锁定量只由下单/支付/取消链路动（批15 拍板 #5）。
     */
    List<StockAnomalyRow> selectStockAnomalies(@Param("limit") int limit);
}
