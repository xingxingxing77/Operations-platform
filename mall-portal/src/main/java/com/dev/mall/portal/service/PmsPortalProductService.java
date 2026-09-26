package com.dev.mall.portal.service;

import com.dev.mall.model.PmsProduct;
import com.dev.mall.portal.domain.PmsPortalProductDetail;
import com.dev.mall.portal.domain.PmsProductCategoryNode;

import java.util.List;

/**
 * 前台商品管理Service
 */
public interface PmsPortalProductService {
    /**
     * 综合搜索商品
     */
    /**
     * 综合搜索（批30 N-11 加了价格区间）。
     *
     * @param minPrice/maxPrice 可空；单位是元。给了就按 {@code price} 闭区间筛，
     *                          区间反了（min &gt; max）或带负数一律拒 —— 不静默返回空列表，
     *                          因为前端看到"空结果"会以为没货，实际是参数错了。
     */
    List<PmsProduct> search(String keyword, Long brandId, Long productCategoryId, Integer pageNum, Integer pageSize,
                            Integer sort, java.math.BigDecimal minPrice, java.math.BigDecimal maxPrice);

    /**
     * 以树形结构获取所有商品分类
     */
    List<PmsProductCategoryNode> categoryTreeList();

    /**
     * 获取前台商品详情
     */
    PmsPortalProductDetail detail(Long id);
}
