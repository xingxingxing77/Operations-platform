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
     * 查询指定商品中，哪些还挂着已付款未完成的订单
     * （{@code oms_order.status} 为 1 待发货 / 2 待收货，且订单自身未软删）。
     *
     * <p>用途只有两个：给调用方返回"为什么删不掉"的具体原因，而不是一句"操作失败"；
     * 以及在执行删除前把整批拒绝（拒一半留一半是更坏的形态）。
     * 本查询不参与正确性判定本身，真正的防删守卫是 {@code updateDeleteStatus} 的 CAS 谓词
     * （条件更新：仅当商品仍满足未删除前提时才生效）。
     */
    List<Long> listIdsWithPaidUnfinishedOrder(@Param("ids") List<Long> ids);
}
