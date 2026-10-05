package com.dev.mall.dao;

import com.dev.mall.dto.PmsBrandCount;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 批172 · 品牌计数的只读 DAO（口径见 {@link PmsBrandCount} 的类注释）。
 *
 * <p>🔴 为什么手写而不是用 MBG 的 {@code countByExample}：品牌下的评价数必须
 * {@code pms_comment JOIN pms_product}（评价表只有 {@code product_id}，没有品牌），
 * MBG 的 Example 查不出来；而按 ids 一次批量出两个数，正好避开逐行 count 的 N+1。
 */
public interface PmsBrandCountDao {

    /**
     * 按品牌 id 批量取两个计数。🔴 只返回**库里存在**的品牌行：不存在的 id 不会补零行，
     * 由服务层区分「0」与「这个品牌不存在」两种情况（前者是数字，后者是脏 id）。
     */
    List<PmsBrandCount> countByBrandIds(@Param("brandIds") List<Long> brandIds);
}
