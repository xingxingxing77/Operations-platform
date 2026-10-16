package com.dev.mall.search.service;

import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductRelatedInfo;
import com.dev.mall.search.domain.EsProductVO;
import org.springframework.data.domain.Page;

import java.util.List;

/**
 * 商品搜索管理Service
 */
public interface EsProductService {
    /**
     * 从数据库中导入所有商品到ES
     */
    int importAll();

    /**
     * 根据id删除商品
     */
    void delete(Long id);

    /**
     * 根据id创建商品
     */
    EsProduct create(Long id);

    /**
     * 批量删除商品
     */
    void delete(List<Long> ids);

    /**
     * 根据关键字搜索名称或者副标题
     */
    Page<EsProduct> search(String keyword, Integer pageNum, Integer pageSize);

    /**
     * 根据关键字搜索名称或者副标题复合查询
     */
    /**
     * 综合搜索（批30 N-11 加价格区间）。
     *
     * @param minPrice/maxPrice 可空；给就按 {@code price} 闭区间筛（ES range），与 portal 那条 DB 搜索同语义。
     *                          区间反了或带负数直接拒，不返回空列表。
     */
    Page<EsProduct> search(String keyword, Long brandId, Long productCategoryId, Integer pageNum, Integer pageSize,
                           Integer sort, java.math.BigDecimal minPrice, java.math.BigDecimal maxPrice);

    /**
     * 按给定 id 取商品文档，并**带上与 {@link #search} 同构的 name 高亮片段**（批72-补；AI 检索那条路展开商品用）。
     *
     * <p>为什么不能各家自己拼：高亮片段是**分析器**的产物（IK 分词 + 同义/大小写折叠），
     * 在 Java 侧拿 {@code query} 去 {@code name} 里做字符串替换**必然**与 `/esProduct/search` 不一致
     * （那正是 2026-09-29 实测里两条查询构造器给出不同结果的同族风险）。所以这里与搜索口共用同一段构造。
     *
     * <p>返回顺序**不保证**（ES 不按入参顺序回），查不到的 id 也不会出现 ⇒ 调用方按自己的顺序重排并跳过缺口。
     */
    List<EsProductVO> highlightByIds(List<Long> ids, String keyword);

    /**
     * 这批 id 里**在 ES 里真有文档**的那些（只读对账口，⛔ 不改索引）。
     *
     * <p>给的是一段 id、还的是一段 id（子集）⇒ 与 {@link #highlightByIds} 同形但不带高亮/关键词
     * （对账只问「在不在」，⛔ 不去猜检索词）。同样**不保证顺序**、查不到的 id 不会出现。
     */
    List<Long> existingDocIds(List<Long> ids);

    /**
     * 根据商品id推荐相关商品
     */
    Page<EsProduct> recommend(Long id, Integer pageNum, Integer pageSize);

    /**
     * 获取搜索词相关品牌、分类、属性
     */
    EsProductRelatedInfo searchRelatedInfo(String keyword);
}
