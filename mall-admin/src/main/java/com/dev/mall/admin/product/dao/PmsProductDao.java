package com.dev.mall.admin.product.dao;

import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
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

    /** 商家商品列表：固定按 merchant_id 过滤，不返回其他商家与平台自营商品。 */
    List<PmsProduct> listMerchantProducts(@Param("merchantId") Long merchantId,
                                         @Param("publishStatus") Integer publishStatus,
                                         @Param("verifyStatus") Integer verifyStatus,
                                         @Param("keyword") String keyword,
                                         @Param("productSn") String productSn,
                                         @Param("brandId") Long brandId,
                                         @Param("productCategoryId") Long productCategoryId);

    /** 商家商品下拉简表：最多 50 条，固定按 merchant_id 过滤。 */
    List<PmsProduct> listMerchantSimple(@Param("merchantId") Long merchantId,
                                        @Param("keyword") String keyword);

    /** 返回 ids 中确实属于该商家的商品 id；调用方拿它和请求 id 集合比对，缺一个即整批 404。 */
    List<Long> listOwnedProductIds(@Param("ids") List<Long> ids, @Param("merchantId") Long merchantId);

    /** 写路径用：同 listOwnedProductIds 但加行锁（SELECT ... FOR UPDATE），须在事务内调用。 */
    List<Long> lockOwnedProductIds(@Param("ids") List<Long> ids, @Param("merchantId") Long merchantId);

    /** 有效购物车行数：未删除且数量 > 0（换商家禁止条件之一）。 */
    int countActiveCartItems(@Param("productId") Long productId);

    /** 在途订单明细行数：父单 delete_status=0 且 status ∈ {0,1,2}（换商家禁止条件之二）。 */
    int countInFlightOrderItems(@Param("productId") Long productId);
}
