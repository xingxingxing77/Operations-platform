package com.dev.mall.search.service.impl;

import cn.hutool.core.collection.ListUtil;
import cn.hutool.core.map.MapUtil;
import cn.hutool.core.util.StrUtil;
import co.elastic.clients.elasticsearch._types.aggregations.*;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.query_dsl.*;
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders;
import co.elastic.clients.util.ObjectBuilder;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.search.dao.EsProductDao;
import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductRelatedInfo;
import com.dev.mall.search.domain.EsProductVO;
import com.dev.mall.search.repository.EsProductRepository;
import com.dev.mall.search.service.EsProductService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.*;
import org.springframework.data.elasticsearch.client.elc.*;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.query.HighlightQuery;
import org.springframework.data.elasticsearch.core.query.highlight.Highlight;
import org.springframework.data.elasticsearch.core.query.highlight.HighlightField;
import org.springframework.data.elasticsearch.core.query.highlight.HighlightFieldParameters;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.web.util.HtmlUtils;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;


/**
 * 搜索商品的 Elasticsearch 读写服务：负责商品文档的全量/单个导入与删除（数据库到 ES 的同步），
 * 以及搜索、推荐、聚合与名称高亮查询。
 */
@Service
public class EsProductServiceImpl implements EsProductService {
    private static final Logger LOGGER = LoggerFactory.getLogger(EsProductServiceImpl.class);

    /** ES 结果窗口（{@code index.max_result_window} 默认值）—— {@link #guardedPageable} 的放行线 */
    static final long ES_MAX_RESULT_WINDOW = 10_000L;
    @Autowired
    private EsProductDao productDao;
    @Autowired
    private EsProductRepository productRepository;
    @Autowired
    private ElasticsearchTemplate elasticsearchTemplate;
    /** 全量导入每批处理的「商品数」（不是 join 后的行数） */
    @Value("${search.import.batch-size:200}")
    private int importBatchSize;

    /**
     * ES 高亮片段里唯一允许出现的标记，是我们自己注入的 &lt;em&gt;/&lt;/em&gt;。
     * 商品名来自后台录入，原样拼给前端等于把「后台填什么、前端解析什么」交给录入方 ——
     * C 端只做 <em>→<span> 的字符串替换后就把整段塞进 rich-text 的 nodes，其余标签会透传。
     * 因此先整体转义，再把我们自己的两个标签还原。
     */
    static String sanitizeHighlight(String fragment) {
        if (fragment == null) {
            return null;
        }
        return HtmlUtils.htmlEscape(fragment)
                .replace("&lt;em&gt;", "<em>")
                .replace("&lt;/em&gt;", "</em>");
    }
    /** 全量导入在售商品到 ES：按主键升序分批写入，返回导入总数。 */
    @Override
    public int importAll() {
        // 全表一条 SELECT（join 属性表后行数是「商品×属性」）加一次 saveAll，目录一大就会 OOM；
        // 因此按主键升序分批：每批先只取 id，再整批取文档，保证同一商品的 attrValueList 不被切断
        int total = 0;
        long afterId = 0L;
        int batchSize = importBatchSize <= 0 ? 200 : importBatchSize;
        while (true) {
            List<Long> ids = productDao.getPublishProductIdsAfter(afterId, batchSize);
            if (CollectionUtils.isEmpty(ids)) {
                break;
            }
            List<EsProduct> batch = productDao.getEsProductListByIds(ids);
            productRepository.saveAll(batch);
            total += batch.size();
            afterId = ids.get(ids.size() - 1);
            LOGGER.info("全量导入进度：已写入 {} 条，最后处理商品 id={}", total, afterId);
            if (ids.size() < batchSize) {
                break;
            }
        }
        return total;
    }

    @Override
    public void delete(Long id) {
        productRepository.deleteById(id);
    }

    /** 按 id 从数据库加载商品并写入 ES（单个商品同步）。 */
    @Override
    public EsProduct create(Long id) {
        EsProduct result = null;
        List<EsProduct> esProductList = productDao.getAllEsProductList(id);
        if (esProductList.size() > 0) {
            EsProduct esProduct = esProductList.get(0);
            result = productRepository.save(esProduct);
        }
        return result;
    }

    @Override
    public void delete(List<Long> ids) {
        if (!CollectionUtils.isEmpty(ids)) {
            List<EsProduct> esProductList = new ArrayList<>();
            for (Long id : ids) {
                EsProduct esProduct = new EsProduct();
                esProduct.setId(id);
                esProductList.add(esProduct);
            }
            productRepository.deleteAll(esProductList);
        }
    }

    /**
     * ES 结果窗口守卫：{@code index.max_result_window} 默认 10000，{@code from+size} 超限时 ES 直接报错；
     * 而本模块的入参守卫只限制了 {@code pageSize≤100}，{@code pageNum} 无上界，
     * 匿名请求 {@code GET /esProduct/search?pageSize=100&pageNum=101} 会以 ES 原始异常抛成
     * HTTP 500 的通用错误响应（{@code /aiSearch} 的回落走同一入口，一并受保护）。
     * 此处提前拦截并返回业务失败响应（HTTP 200 + code:500 + 可读错误信息），
     * 边界取 {@code from+size == 10000}（真实 ES 的放行线）。
     */
    static Pageable guardedPageable(Integer pageNum, Integer pageSize) {
        long from = (long) pageNum * pageSize;
        if (from + pageSize > ES_MAX_RESULT_WINDOW) {
            Asserts.fail("翻页过深：最多只能取前 " + ES_MAX_RESULT_WINDOW + " 条");
        }
        return PageRequest.of(pageNum, pageSize);
    }

    /**
     * 搜索商品
     */
    @Override
    public Page<EsProduct> search(String keyword, Integer pageNum, Integer pageSize) {
        Pageable pageable = guardedPageable(pageNum, pageSize);
        return productRepository.findByNameOrSubTitleOrKeywords(keyword, keyword, keyword, pageable);
    }

    /** 多条件搜索：品牌/分类/价格过滤 + 关键字加权打分（名称>副标题>关键词），支持多档排序与名称高亮。 */
    @Override
    public Page<EsProduct> search(String keyword, Long brandId, Long productCategoryId, Integer pageNum, Integer pageSize,
                                  Integer sort, BigDecimal minPrice, BigDecimal maxPrice) {
        if (minPrice != null && minPrice.signum() < 0) {
            Asserts.fail("价格区间不合法");
        }
        if (maxPrice != null && maxPrice.signum() < 0) {
            Asserts.fail("价格区间不合法");
        }
        if (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0) {
            Asserts.fail("价格区间不合法");
        }
        Pageable pageable = guardedPageable(pageNum, pageSize);
        NativeQueryBuilder nativeQueryBuilder = new NativeQueryBuilder();
        //分页
        nativeQueryBuilder.withPageable(pageable);
        //过滤：品牌/分类/价格区间合进同一个 bool（不能各写一次 withFilter——后者会覆盖前者）
        final boolean hasMin = minPrice != null;
        final boolean hasMax = maxPrice != null;
        if (brandId != null || productCategoryId != null || hasMin || hasMax) {
            Query boolQuery = QueryBuilders.bool(builder -> {
                if (brandId != null) {
                    builder.must(QueryBuilders.term(b -> b.field("brandId").value(brandId)));
                }
                if (productCategoryId != null) {
                    builder.must(QueryBuilders.term(b -> b.field("productCategoryId").value(productCategoryId)));
                }
                if (hasMin || hasMax) {
                    // 只给一端就是半开区间，与 portal 的 DB 搜索同语义
                    builder.must(QueryBuilders.range(b -> b.number(n -> {
                        n.field("price");
                        if (hasMin) {
                            n.gte(minPrice.doubleValue());
                        }
                        if (hasMax) {
                            n.lte(maxPrice.doubleValue());
                        }
                        return n;
                    })));
                }
                return builder;
            });
            nativeQueryBuilder.withFilter(boolQuery);
        }
        //搜索
        if (StrUtil.isEmpty(keyword)) {
            nativeQueryBuilder.withQuery(QueryBuilders.matchAll(builder -> builder));
        } else {
            List<FunctionScore> functionScoreList = new ArrayList<>();
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("name").query(keyword)))
                    .weight(10.0)
                    .build());
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("subTitle").query(keyword)))
                    .weight(5.0)
                    .build());
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("keywords").query(keyword)))
                    .weight(2.0)
                    .build());
            FunctionScoreQuery.Builder functionScoreQueryBuilder = QueryBuilders.functionScore()
                    .functions(functionScoreList)
                    .scoreMode(FunctionScoreMode.Sum)
                    .minScore(2.0);
            nativeQueryBuilder.withQuery(builder -> builder.functionScore(functionScoreQueryBuilder.build()));
        }
        //排序
        if(sort==1){
            //按新品从新到旧
            nativeQueryBuilder.withSort(Sort.by(Sort.Order.desc("id")));
        }else if(sort==2){
            //按销量从高到低
            nativeQueryBuilder.withSort(Sort.by(Sort.Order.desc("sale")));
        }else if(sort==3){
            //按价格从低到高
            nativeQueryBuilder.withSort(Sort.by(Sort.Order.asc("price")));
        }else if(sort==4){
            //按价格从高到低
            nativeQueryBuilder.withSort(Sort.by(Sort.Order.desc("price")));
        }
        //按相关度
        nativeQueryBuilder.withSort(Sort.by(Sort.Order.desc("_score")));
        withNameHighlight(nativeQueryBuilder, keyword);
        NativeQuery nativeQuery = nativeQueryBuilder.build();
        LOGGER.info("DSL:{}", nativeQuery.getQuery().toString());
        SearchHits<EsProduct> searchHits = elasticsearchTemplate.search(nativeQuery, EsProduct.class);
        if(searchHits.getTotalHits()<=0){
            return new PageImpl<>(ListUtil.empty(),pageable,0);
        }
        //高亮片段回填到 VO，不污染 @Document 实体
        List<EsProduct> searchProductList = new ArrayList<>(searchHits.getSearchHits().size());
        for (SearchHit<EsProduct> searchHit : searchHits) {
            searchProductList.add(toVoWithHighlight(searchHit));
        }
        return new PageImpl<>(searchProductList,pageable,searchHits.getTotalHits());
    }

    /** 按 id 精确取文档并回填名称高亮片段。 */
    @Override
    public List<EsProductVO> highlightByIds(List<Long> ids, String keyword) {
        if (CollectionUtils.isEmpty(ids)) {
            return ListUtil.empty();
        }
        NativeQueryBuilder nativeQueryBuilder = new NativeQueryBuilder();
        // 只按 id 取这批文档：每个 id 一个 term 子句放进 should（不拿 match 去猜——这里要的是"就是这几条"）
        List<Query> idClauses = new ArrayList<>(ids.size());
        for (Long id : ids) {
            idClauses.add(QueryBuilders.term(b -> b.field("id").value(id)));
        }
        nativeQueryBuilder.withQuery(QueryBuilders.bool(b -> b.should(idClauses).minimumShouldMatch("1")));
        nativeQueryBuilder.withPageable(PageRequest.of(0, ids.size()));
        // 与 /esProduct/search 同一段高亮构造（抽成 withNameHighlight）：
        //    两处各写一份的话，改了一处另一处会静默不一致
        withNameHighlight(nativeQueryBuilder, keyword);
        SearchHits<EsProduct> hits = elasticsearchTemplate.search(nativeQueryBuilder.build(), EsProduct.class);
        List<EsProductVO> vos = new ArrayList<>(hits.getSearchHits().size());
        for (SearchHit<EsProduct> hit : hits) {
            vos.add(toVoWithHighlight(hit));
        }
        return vos;
    }

    /** 过滤出在 ES 中实际存在的文档 id。 */
    @Override
    public List<Long> existingDocIds(List<Long> ids) {
        if (CollectionUtils.isEmpty(ids)) {
            return ListUtil.empty();
        }
        NativeQueryBuilder nativeQueryBuilder = new NativeQueryBuilder();
        // 与 highlightByIds 同一段 id 取法（term 子句放进 should，不拿 match 去猜）：只差不带高亮
        List<Query> idClauses = new ArrayList<>(ids.size());
        for (Long id : ids) {
            idClauses.add(QueryBuilders.term(b -> b.field("id").value(id)));
        }
        nativeQueryBuilder.withQuery(QueryBuilders.bool(b -> b.should(idClauses).minimumShouldMatch("1")));
        nativeQueryBuilder.withPageable(PageRequest.of(0, ids.size()));
        SearchHits<EsProduct> hits = elasticsearchTemplate.search(nativeQueryBuilder.build(), EsProduct.class);
        List<Long> found = new ArrayList<>(hits.getSearchHits().size());
        for (SearchHit<EsProduct> hit : hits) {
            EsProduct doc = hit.getContent();
            if (doc != null && doc.getId() != null) {
                found.add(doc.getId());
            }
        }
        return found;
    }

    /**
     * 名称高亮：给 {@code name} 字段单独指定 {@code highlightQuery}。
     *
     * <p>为什么必须单独指定：主查询是 function_score 且只带 functions-as-filter，顶层没有 query，
     * 高亮器取不到检索词（实测验证过）。
     * 这段被 {@link #search} 与 {@link #highlightByIds} 共用——两处各写一份就会静默漂移。
     */
    private static void withNameHighlight(NativeQueryBuilder nativeQueryBuilder, String keyword) {
        if (StrUtil.isEmpty(keyword)) {
            return;
        }
        HighlightFieldParameters highlightFieldParameters = HighlightFieldParameters.builder()
                .withHighlightQuery(new NativeQuery(QueryBuilders.multiMatch(builder -> builder
                        .query(keyword)
                        .fields("name", "subTitle", "keywords"))))
                .build();
        nativeQueryBuilder.withHighlightQuery(new HighlightQuery(
                new Highlight(List.of(new HighlightField("name", highlightFieldParameters))),
                EsProduct.class));
    }

    /** 命中 → 带高亮片段的 VO（`sanitizeHighlight` 是唯一允许 `<em>` 透过来的出口）。 */
    private static EsProductVO toVoWithHighlight(SearchHit<EsProduct> searchHit) {
        EsProductVO productVO = new EsProductVO();
        BeanUtils.copyProperties(searchHit.getContent(), productVO);
        List<String> highlightFragments = searchHit.getHighlightField("name");
        if (!highlightFragments.isEmpty()) {
            productVO.setHighlightName(sanitizeHighlight(highlightFragments.get(0)));
        }
        return productVO;
    }

    /** 相似商品推荐：以指定商品的名称/副标题/关键词/品牌/分类加权检索，并排除自身。 */
    @Override
    public Page<EsProduct> recommend(Long id, Integer pageNum, Integer pageSize) {
        Pageable pageable = guardedPageable(pageNum, pageSize);
        List<EsProduct> esProductList = productDao.getAllEsProductList(id);
        if (esProductList.size() > 0) {
            EsProduct esProduct = esProductList.get(0);
            String keyword = esProduct.getName();
            Long brandId = esProduct.getBrandId();
            Long productCategoryId = esProduct.getProductCategoryId();
            //构建查询条件
            NativeQueryBuilder nativeQueryBuilder = new NativeQueryBuilder();
            //分页
            nativeQueryBuilder.withPageable(pageable);
            //用于过滤掉相同的商品
            nativeQueryBuilder.withFilter(QueryBuilders.bool(build -> build.mustNot(QueryBuilders.term(b->b.field("id").value(id)))));
            //根据商品标题、品牌、分类进行搜索
            List<FunctionScore> functionScoreList = new ArrayList<>();
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("name").query(keyword)))
                    .weight(8.0)
                    .build());
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("subTitle").query(keyword)))
                    .weight(2.0)
                    .build());
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("keywords").query(keyword)))
                    .weight(2.0)
                    .build());
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("brandId").query(brandId)))
                    .weight(5.0)
                    .build());
            functionScoreList.add(new FunctionScore.Builder()
                    .filter(QueryBuilders.match(builder -> builder.field("productCategoryId").query(productCategoryId)))
                    .weight(3.0)
                    .build());
            FunctionScoreQuery.Builder functionScoreQueryBuilder = QueryBuilders.functionScore()
                    .functions(functionScoreList)
                    .scoreMode(FunctionScoreMode.Sum)
                    .minScore(2.0);
            nativeQueryBuilder.withQuery(builder -> builder.functionScore(functionScoreQueryBuilder.build()));
            NativeQuery nativeQuery = nativeQueryBuilder.build();
            LOGGER.info("DSL:{}", nativeQuery.getQuery().toString());
            SearchHits<EsProduct> searchHits = elasticsearchTemplate.search(nativeQuery, EsProduct.class);
            if(searchHits.getTotalHits()<=0){
                return new PageImpl<>(ListUtil.empty(),pageable,0);
            }
            List<EsProduct> searchProductList = searchHits.stream().map(SearchHit::getContent).collect(Collectors.toList());
            return new PageImpl<>(searchProductList,pageable,searchHits.getTotalHits());
        }
        return new PageImpl<>(ListUtil.empty());
    }

    /** 聚合出品牌名、分类名与规格属性（type=1）的搜索联想信息。 */
    @Override
    public EsProductRelatedInfo searchRelatedInfo(String keyword) {
        NativeQueryBuilder nativeQueryBuilder = new NativeQueryBuilder();
        //搜索条件
        if(StrUtil.isEmpty(keyword)){
            nativeQueryBuilder.withQuery(QueryBuilders.matchAll(builder -> builder));
        }else{
            nativeQueryBuilder.withQuery(QueryBuilders.multiMatch(builder -> builder.fields("name","subTitle","keywords").query(keyword)));
        }
        //聚合搜索品牌名称
        nativeQueryBuilder.withAggregation("brandNames",AggregationBuilders.terms(builder -> builder.field("brandName").size(10)));
        //聚合搜索分类名称
        nativeQueryBuilder.withAggregation("productCategoryNames",AggregationBuilders.terms(builder -> builder.field("productCategoryName").size(10)));
        //聚合搜索商品属性，去除type=0的属性
        Aggregation aggregation = new Aggregation.Builder().nested(builder -> builder.path("attrValueList"))
                .aggregations("productAttrs",new Aggregation.Builder()
                        .filter(b->b.term(a->a.field("attrValueList.type").value("1")))
                        .aggregations("attrIds",new Aggregation.Builder().terms(b->b.field("attrValueList.productAttributeId").size(10))
                                .aggregations("attrValues",new Aggregation.Builder().terms(b->b.field("attrValueList.value").size(10)).build())
                                .aggregations("attrNames",new Aggregation.Builder().terms(b->b.field("attrValueList.name").size(10)).build())
                                .build()).build()).build();
        nativeQueryBuilder.withAggregation("allAttrValues",aggregation);
        NativeQuery nativeQuery = nativeQueryBuilder.build();
        LOGGER.info("DSL:{}", nativeQueryBuilder.getQuery().toString());
        SearchHits<EsProduct> searchHits = elasticsearchTemplate.search(nativeQuery, EsProduct.class);
        return convertProductRelatedInfo(searchHits);
    }

    /**
     * 将返回结果转换为对象
     */
    private EsProductRelatedInfo convertProductRelatedInfo(SearchHits<EsProduct> response) {
        EsProductRelatedInfo productRelatedInfo = new EsProductRelatedInfo();
        Map<String, ElasticsearchAggregation> esAggregationMap = ((ElasticsearchAggregations) response.getAggregations()).aggregationsAsMap();
        //设置品牌
        ElasticsearchAggregation brandNames = esAggregationMap.get("brandNames");
        List<String> brandNameList = new ArrayList<>();
        List<StringTermsBucket> brandNameBuckets = ((StringTermsAggregate) brandNames.aggregation().getAggregate()._get()).buckets().array();
        for(int i = 0; i<brandNameBuckets.size(); i++){
            brandNameList.add(brandNameBuckets.get(i).key().stringValue());
        }
        productRelatedInfo.setBrandNames(brandNameList);
        //设置分类
        ElasticsearchAggregation productCategoryNames = esAggregationMap.get("productCategoryNames");
        List<String> productCategoryNameList = new ArrayList<>();
        List<StringTermsBucket> productCategoryNameBuckets = ((StringTermsAggregate) productCategoryNames.aggregation().getAggregate()._get()).buckets().array();
        for(int i = 0; i<productCategoryNameBuckets.size(); i++){
            productCategoryNameList.add(productCategoryNameBuckets.get(i).key().stringValue());
        }
        productRelatedInfo.setProductCategoryNames(productCategoryNameList);
        //设置参数
        ElasticsearchAggregation productAttrs = esAggregationMap.get("allAttrValues");
        List<LongTermsBucket> attrIdBuckets = ((LongTermsAggregate) ((FilterAggregate) ((NestedAggregate) productAttrs.aggregation().getAggregate()._get()).aggregations().get("productAttrs")._get()).aggregations().get("attrIds")._get()).buckets().array();
        List<EsProductRelatedInfo.ProductAttr> attrList = new ArrayList<>();
        for (LongTermsBucket item : attrIdBuckets) {
            EsProductRelatedInfo.ProductAttr attr = new EsProductRelatedInfo.ProductAttr();
            attr.setAttrId(item.key());
            List<String> attrValueList = new ArrayList<>();
            List<StringTermsBucket> attrValues = ((StringTermsAggregate) item.aggregations().get("attrValues")._get()).buckets().array();
            List<StringTermsBucket> attrNames = ((StringTermsAggregate) item.aggregations().get("attrNames")._get()).buckets().array();
            for (StringTermsBucket attrValue : attrValues) {
                attrValueList.add(attrValue.key().stringValue());
            }
            attr.setAttrValues(attrValueList);
            if(!CollectionUtils.isEmpty(attrNames)){
                String attrName = attrNames.get(0).key().stringValue();
                attr.setAttrName(attrName);
            }
            attrList.add(attr);
        }
        productRelatedInfo.setProductAttrs(attrList);
        return productRelatedInfo;
    }
}
