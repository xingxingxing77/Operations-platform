package com.dev.mall.admin.product.dao;

import com.dev.mall.admin.product.dto.PmsBrandCount;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 品牌计数的只读 DAO（计数含义见 {@link PmsBrandCount} 的类注释）。
 *
 * <p>为什么手写而不用 MBG 的 {@code countByExample}：品牌下的评价数需要
 * {@code pms_comment JOIN pms_product}（评价表只有 {@code product_id}，没有品牌列），
 * Example 查询做不到；且按品牌 id 一次批量取多个计数，避免逐品牌 count 的 N+1 查询。
 */
public interface PmsBrandCountDao {

    /**
     * 按品牌 id 批量取两个计数。只返回库中存在的品牌行：不存在的 id 不会补零行，
     * 由服务层区分「计数为 0」与「品牌不存在」两种情况（前者是真实数字，后者是无效 id）。
     */
    List<PmsBrandCount> countByBrandIds(@Param("brandIds") List<Long> brandIds);
}
