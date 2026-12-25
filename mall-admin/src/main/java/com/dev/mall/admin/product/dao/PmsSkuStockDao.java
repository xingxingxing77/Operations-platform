package com.dev.mall.admin.product.dao;

import com.dev.mall.admin.inventory.dto.StockAnomalyRow;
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
     * 只读对账：列出库存账面异常的 SKU 行（{@code lock_stock < 0}，或可售量 {@code stock - lock_stock < 0}）。
     * 本项目刻意<b>不提供</b>「后台直接修改锁定库存」的写入口：锁定库存只由下单/支付/取消链路变更。
     */
    List<StockAnomalyRow> selectStockAnomalies(@Param("limit") int limit);

    /**
     * 显式删除单条 SKU：删除条件写在 WHERE 里，一条语句同时完成「归属正确」与「无库存占用」两重判定，
     * 避免「先查再删」在两步之间被并发下单插入新的锁定（与 portal 的 {@code releaseSkuStockLock} 同一形状：
     * 靠受影响行数判断结果，不靠事前的 SELECT）。
     *
     * <p>条件 {@code IFNULL(lock_stock, 0) = 0} 同时挡掉两种情况：大于 0 表示在途订单仍锁定着库存；
     * 小于 0 是只读对账要暴露的异常数据行（例如种子数据中 sku 98 的 -24、sku 102 的 -8），
     * 不允许从这个入口删除。返回 0 时由服务层回读并归类原因，本方法不返回「为什么没删」。
     */
    int deleteByIdIfIdle(@Param("id") Long id, @Param("pid") Long pid);
}
