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

    /**
     * 显式删除单条 SKU：守卫写在 WHERE 里，一条语句做完「归属 + 账面」两重判定，
     * 免得「先查再删」在两句之间被并发下单插进来（形状照 portal 的 {@code releaseSkuStockLock}：
     * 靠受影响行数判别，不靠事前的 SELECT）。
     *
     * <p>条件 {@code IFNULL(lock_stock, 0) = 0} 同时挡掉两种账面：{@code >0} 是在途订单还锁着货，
     * {@code <0} 是只读对账要点名暴露的坏账行（种子库 sku 98 的 -24、102 的 -8 就是这种一手证据，
     * 不许从这个入口顺手移出库里）。返回 0 时由服务层回读归类原因，本方法不回「为什么没删」。
     */
    int deleteByIdIfIdle(@Param("id") Long id, @Param("pid") Long pid);
}
