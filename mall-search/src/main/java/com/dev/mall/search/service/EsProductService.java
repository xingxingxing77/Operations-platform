package com.dev.mall.search.service;

import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductRelatedInfo;
import com.dev.mall.search.domain.EsProductVO;
import org.springframework.data.domain.Page;

import java.util.List;

/**
 * 商品搜索管理 Service：维护 ES 商品索引（全量导入、单条/批量增删）并提供搜索、高亮、推荐等查询契约。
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
     * 综合搜索：按关键字匹配名称或副标题，支持品牌、分类、排序与价格区间过滤。
     *
     * @param minPrice/maxPrice 可空；给了就按 {@code price} 闭区间筛（ES range），与 portal 侧的 DB 搜索同语义。
     *                          区间反了或带负数直接拒绝，不返回空列表。
     */
    Page<EsProduct> search(String keyword, Long brandId, Long productCategoryId, Integer pageNum, Integer pageSize,
                           Integer sort, java.math.BigDecimal minPrice, java.math.BigDecimal maxPrice);

    /**
     * 按给定 id 取商品文档，并带上与 {@link #search} 相同构造的 name 高亮片段（AI 检索展开商品时使用）。
     *
     * <p>为什么不能由调用方自己拼：高亮片段是分析器的产物（IK 分词 + 同义词/大小写折叠），
     * 在 Java 侧拿 {@code query} 去 {@code name} 里做字符串替换，结果必然与 {@code /esProduct/search} 不一致。
     * 所以这里与搜索接口共用同一段高亮构造。
     *
     * <p>返回顺序不保证（ES 不按入参顺序返回），查不到的 id 也不会出现在结果里，调用方需按自己的顺序重排并跳过缺口。
     */
    List<EsProductVO> highlightByIds(List<Long> ids, String keyword);

    /**
     * 返回这批 id 中在 ES 里确实存在文档的那些（只读对账接口，不改索引）。
     *
     * <p>入参一段 id、返回其子集，与 {@link #highlightByIds} 同形但不带高亮与关键词
     * （对账只关心"在不在"，不去猜检索词）。同样不保证顺序，查不到的 id 不会出现。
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
