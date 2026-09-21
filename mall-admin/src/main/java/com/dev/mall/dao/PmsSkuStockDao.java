package com.dev.mall.dao;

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
}
