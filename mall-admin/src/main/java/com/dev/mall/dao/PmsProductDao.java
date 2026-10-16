package com.dev.mall.dao;

import com.dev.mall.dto.PmsProductResult;
import org.apache.ibatis.annotations.Param;

import java.util.List;


/**
 * 自定义商品管理Dao
 */
public interface PmsProductDao {
    /**
     * 获取商品编辑信息
     */
    PmsProductResult getUpdateInfo(@Param("id") Long id);

    /**
     * MO-D104-2b · 点名商品里，哪些头上还挂着**已付款未完成**的订单
     * （{@code oms_order.status} 1 待发货 / 2 待收货，且订单自身未软删）。
     *
     * <p>用途只有两个：给调用方「为什么删不掉」而不是一句「操作失败」，以及在写之前把**整批**拒掉
     * （拒一半留一半是更坏的形态）。它不参与正确性判定本身 —— 判定在 {@code updateDeleteStatus} 的 CAS 谓词里。
     */
    List<Long> listIdsWithPaidUnfinishedOrder(@Param("ids") List<Long> ids);
}
