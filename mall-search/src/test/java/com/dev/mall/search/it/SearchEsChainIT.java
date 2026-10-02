package com.dev.mall.search.it;

import com.dev.mall.search.dao.EsProductDao;
import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductVO;
import com.dev.mall.search.repository.EsProductRepository;
import com.dev.mall.search.service.EsProductService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M-REG 网外④的 ES 半边：把统一步验 B5 只有 curl 读数的两条判据固化进 JVM。
 *
 * <p>对着的是 Testcontainers 自起的独立 MySQL + 独立 ES（{@link SearchItMiddleware}），
 * 与共享的 mall-mysql / mall-es 无关，也不打任何 SQL 到共享库。
 *
 * <p>🔴 本类只固化既有行为，**不引入 ES/DB 同步**（「写成功后单条重建」是已移交用户的口径）。
 */
@Tag("integration")
@ActiveProfiles("it") // application.yml 的 active=dev 会去吃 application-dev.yml 里那条无 optional: 前缀的 nacos 配置导入
@SpringBootTest(properties = {
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.boot.admin.client.enabled=false",
})
@DisplayName("ES 链路：分批全量导入 + 服务端高亮清洗（真 ES + 真 MySQL）")
class SearchEsChainIT {

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        SearchItMiddleware.start();
        registry.add("spring.datasource.url", SearchItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", SearchItMiddleware::username);
        registry.add("spring.datasource.password", SearchItMiddleware::password);
        registry.add("spring.elasticsearch.uris", SearchItMiddleware::esUri);
        // application.yml 里是 ${MALL_INTERNAL_TOKEN} 且刻意无默认值（D41 fail-loud）⇒ 测试自己给一枚
        registry.add("mall.internal.token", () -> "it-only-internal-token");
        // B5 的读数口径：默认 200 条一批下「日志出现多条批次行」根本不可能，必须压到 5 才走得出多批
        registry.add("search.import.batch-size", () -> "5");
    }

    @Autowired
    private EsProductService esProductService;

    @Autowired
    private EsProductRepository esProductRepository;

    @Autowired
    private EsProductDao esProductDao;

    private static final String PUBLISHED_WHERE = "delete_status = 0 AND publish_status = 1";

    @Test
    @DisplayName("T-32：batch-size=5 时全量导入逐批推进，一条不丢且嵌套属性不被切断")
    void batchedImportCoversEveryPublishedProductAndKeepsAttrValuesWhole() {
        long published = SearchItMiddleware.scalarLong("SELECT COUNT(*) FROM pms_product WHERE " + PUBLISHED_WHERE);
        assertThat(published).as("种子里已发布商品数，为 0 则夹具漂了").isPositive();

        // 分批驱动查询本身：limit 生效，且按主键升序（下一步的 afterId 靠它推进）
        List<Long> firstBatch = esProductDao.getPublishProductIdsAfter(0L, 5);
        assertThat(firstBatch).as("首批只取 5 个 id").hasSize(5);
        assertThat(firstBatch).as("按主键升序").isSorted();

        int imported = esProductService.importAll();

        assertThat(imported).as("导入条数 = 库里已发布商品数（分批不丢条）").isEqualTo(published);
        assertThat(esProductRepository.count()).as("ES 里的文档数与 DB 口径一致").isEqualTo(published);

        // 反证点：按「商品×属性」的行数分批会把同一个商品的 attrValueList 劈成两半，后一批覆盖成残缺文档
        Long attrRichId = Long.valueOf(SearchItMiddleware.scalarString(
                "SELECT pav.product_id FROM pms_product_attribute_value pav"
                        + " JOIN pms_product p ON p.id = pav.product_id"
                        + " WHERE p.delete_status = 0 AND p.publish_status = 1"
                        + " GROUP BY pav.product_id ORDER BY COUNT(DISTINCT pav.id) DESC, pav.product_id ASC LIMIT 1"));
        long attrValues = SearchItMiddleware.scalarLong(
                "SELECT COUNT(DISTINCT id) FROM pms_product_attribute_value WHERE product_id = " + attrRichId);
        Optional<EsProduct> indexed = esProductRepository.findById(attrRichId);
        assertThat(indexed).as("属性最多的已发布商品必须进了 ES").isPresent();
        assertThat(indexed.orElseThrow().getAttrValueList())
                .as("商品 " + attrRichId + " 的 attrValueList 完整（未被分批切断）")
                .hasSize((int) attrValues);
    }

    @Test
    @DisplayName("T-34 服务端半边：真 ES 往返的高亮只剩自注入的 <em>，商品名里的标签被转义")
    void serverSideHighlightEscapesNameTagsAndKeepsOnlyEmMarkers() {
        Long targetId = Long.valueOf(SearchItMiddleware.scalarString(
                "SELECT id FROM pms_product WHERE " + PUBLISHED_WHERE + " ORDER BY id ASC LIMIT 1"));
        // 后台录入的商品名带脚本标签：改的是容器里的独立库，不碰共享 mall 库
        SearchItMiddleware.update("UPDATE pms_product SET name = '自动化测试跑步耳机<script>alert(1)</script>'"
                + " WHERE id = " + targetId);

        EsProduct indexed = esProductService.create(targetId);
        assertThat(indexed).as("create 把该行写进了 ES").isNotNull();

        Page<EsProduct> page = esProductService.search("耳机", null, null, 0, 5, 0, null, null);
        EsProduct hit = page.getContent().stream().filter(p -> targetId.equals(p.getId())).findFirst().orElse(null);
        assertThat(hit).as("阳性对照：关键词必须命中这条文档，否则「没有 <script>」只是因为没搜到").isNotNull();

        String highlightName = ((EsProductVO) hit).getHighlightName();
        assertThat(highlightName).as("高亮片段带回了 <em> 标记").contains("<em>");
        assertThat(highlightName).doesNotContain("<script>").doesNotContain("alert(1)<");
        assertThat(highlightName).as("其余标签整体转义后回显").contains("&lt;script&gt;");
    }

    /**
     * 批72-补：`/aiSearch` 那条路展开商品走的就是 {@link EsProductService#highlightByIds}。
     * 它以前用裸 `findAllById` ⇒ 同一个搜索页，匿名走 BM25 有高亮、登录带票走 AI 路径没高亮。
     *
     * <p>只能对真 ES 测：高亮是**分析器**产物，Java 侧拼不出来。所以这里同时钉
     * ① 给到的 id 真取回、② 关键词在文档里就有 `<em>`、③ **换一个查不到的词就没有高亮**
     * —— 第 ③ 条是前两条的阳性对照，否则「高亮非空」可能恒真。
     */
    @Test
    @DisplayName("批72-补：highlightByIds 对给定 id 真回高亮，且词不在文档里时不回（AI 检索展开商品走它）")
    void highlightByIdsReturnsHighlightFromRealEs() {
        Long targetId = Long.valueOf(SearchItMiddleware.scalarString(
                "SELECT id FROM pms_product WHERE " + PUBLISHED_WHERE + " ORDER BY id ASC LIMIT 1"));
        SearchItMiddleware.update("UPDATE pms_product SET name = '自动化测试跑步耳机<script>alert(1)</script>'"
                + " WHERE id = " + targetId);
        esProductService.create(targetId);

        List<EsProductVO> hits = esProductService.highlightByIds(List.of(targetId), "耳机");
        assertThat(hits).as("阳性对照：给到的 id 必须真取回来").hasSize(1);
        assertThat(hits.get(0).getId()).isEqualTo(targetId);
        String highlightName = hits.get(0).getHighlightName();
        assertThat(highlightName).as("真 ES 的高亮真带到了 VO 上").isNotNull().contains("<em>");
        assertThat(highlightName).as("清洗仍然生效（复用 sanitizeHighlight，与搜索口同一段）")
                .contains("&lt;script&gt;").doesNotContain("<script>");

        List<EsProductVO> none = esProductService.highlightByIds(List.of(targetId), "完全不相关的词xyz");
        assertThat(none).as("id 仍在 ⇒ 文档照取回").hasSize(1);
        assertThat(none.get(0).getHighlightName())
                .as("词不在文档里 ⇒ highlightName 必须为 null（否则上面那条是恒真）").isNull();
    }

    /**
     * 批30 N-11（ES 半边）。这条只能对着真 ES 测：
     * 区间子句写错形态（字段没映射成数值、range 落在 filter 外、term 与 range 各写一次 withFilter 互相覆盖）
     * 在单测里全都看不出来，读数只会是「0 命中」。
     *
     * <p>口径：预期值一律从<b>同一台容器库</b>现算，不写死价格；
     * 🔴 每条区间断言都配一条「不带区间」的阳性对照，否则「命中数相等」可能是两边都为零。
     */
    @Test
    @DisplayName("批30 N-11：闭区间/半开区间/全区间与 DB 口径逐条相等，且与品牌 term 挂在同一个 bool 里同时生效")
    void priceRangeFilterMatchesDbCountAndComposesWithBrandTerm() {
        long published = SearchItMiddleware.scalarLong("SELECT COUNT(*) FROM pms_product WHERE " + PUBLISHED_WHERE);
        assertThat(esProductService.importAll())
                .as("前置：本用例自己灌全量（不依赖方法执行顺序），条数 = 库里已发布数").isEqualTo((int) published);

        long loCents = SearchItMiddleware.scalarLong(
                "SELECT CAST(MIN(price) * 100 AS SIGNED) FROM pms_product WHERE " + PUBLISHED_WHERE);
        long hiCents = SearchItMiddleware.scalarLong(
                "SELECT CAST(MAX(price) * 100 AS SIGNED) FROM pms_product WHERE " + PUBLISHED_WHERE);
        assertThat(hiCents).as("⚪ 种子价必须拉开，否则区间筛不出东西，整条判据会假绿").isGreaterThan(loCents);
        java.math.BigDecimal lo = java.math.BigDecimal.valueOf(loCents).movePointLeft(2);
        java.math.BigDecimal hi = java.math.BigDecimal.valueOf(hiCents).movePointLeft(2);
        long countAtLo = SearchItMiddleware.scalarLong(
                "SELECT COUNT(*) FROM pms_product WHERE " + PUBLISHED_WHERE + " AND CAST(price * 100 AS SIGNED) = " + loCents);
        long countAtHi = SearchItMiddleware.scalarLong(
                "SELECT COUNT(*) FROM pms_product WHERE " + PUBLISHED_WHERE + " AND CAST(price * 100 AS SIGNED) = " + hiCents);

        // ① 最窄闭区间 [lo,lo]
        Page<EsProduct> onlyLo = esProductService.search(null, null, null, 0, 100, 0, lo, lo);
        assertThat(onlyLo.getTotalElements()).as("区间 [lo,lo] 命中数 = DB 里这一档的条数（" + lo + "）").isEqualTo(countAtLo);
        onlyLo.getContent().forEach(p ->
                assertThat(p.getPrice()).as("命中价必须落在区间内").isEqualByComparingTo(lo));

        // ② 半开区间 [hi, +∞)
        Page<EsProduct> fromHi = esProductService.search(null, null, null, 0, 100, 0, hi, null);
        assertThat(fromHi.getTotalElements()).as("只给下界就是半开区间，命中数 = DB 里最贵那一档").isEqualTo(countAtHi);
        fromHi.getContent().forEach(p ->
                assertThat(p.getPrice()).as("命中价不得低于下界").isGreaterThanOrEqualTo(hi));

        // ③ 全区间不丢条（阳性对照：区间放到最大应当等于不带区间）
        assertThat(esProductService.search(null, null, null, 0, 100, 0, lo, hi).getTotalElements())
                .as("最宽区间不筛掉任何东西").isEqualTo(published);

        // ④ 🔴 与品牌 term 的合并：改前各写一次 withFilter 的话，后一次会把前一次整条覆盖掉
        // 挑一个「同品牌下有多种价」的品牌，这样「加了区间必然变少」是构造出来的，不靠运气
        Long multiPriceBrand = Long.valueOf(SearchItMiddleware.scalarString(
                "SELECT brand_id FROM pms_product WHERE " + PUBLISHED_WHERE + " AND brand_id IS NOT NULL"
                        + " GROUP BY brand_id HAVING COUNT(DISTINCT price) > 1 ORDER BY COUNT(*) DESC, brand_id ASC LIMIT 1"));
        long brandMinCents = SearchItMiddleware.scalarLong(
                "SELECT CAST(MIN(price) * 100 AS SIGNED) FROM pms_product WHERE " + PUBLISHED_WHERE
                        + " AND brand_id = " + multiPriceBrand);
        java.math.BigDecimal brandMin = java.math.BigDecimal.valueOf(brandMinCents).movePointLeft(2);
        long expectBoth = SearchItMiddleware.scalarLong(
                "SELECT COUNT(*) FROM pms_product WHERE " + PUBLISHED_WHERE + " AND brand_id = " + multiPriceBrand
                        + " AND CAST(price * 100 AS SIGNED) = " + brandMinCents);
        Page<EsProduct> brandOnly = esProductService.search(null, multiPriceBrand, null, 0, 100, 0, null, null);
        assertThat(brandOnly.getTotalElements())
                .as("只带品牌的命中数 = DB 同品牌已发布数（先证明请求真发对了）").isEqualTo(
                        SearchItMiddleware.scalarLong("SELECT COUNT(*) FROM pms_product WHERE " + PUBLISHED_WHERE
                                + " AND brand_id = " + multiPriceBrand));
        Page<EsProduct> brandAndRange = esProductService.search(null, multiPriceBrand, null, 0, 100, 0, brandMin, brandMin);
        assertThat(brandAndRange.getTotalElements())
                .as("品牌 " + multiPriceBrand + " + 区间 [min,min] 的命中数 = DB 同条件计数").isEqualTo(expectBoth);
        assertThat(brandOnly.getTotalElements())
                .as("🔴 阳性对照：带区间必须真的比只带品牌少，否则 ④ 是恒真断言").isGreaterThan(expectBoth);
        brandAndRange.getContent().forEach(p -> {
            assertThat(p.getBrandId()).as("加了区间之后 term 条件不许失效").isEqualTo(multiPriceBrand);
            assertThat(p.getPrice()).as("加了品牌之后 range 条件不许失效").isEqualByComparingTo(brandMin);
        });

        // ⑤ 空区间是正常业务态（0 命中，不是报错）
        assertThat(esProductService.search(null, null, null, 0, 100, 0,
                hi.add(new java.math.BigDecimal("0.01")), null).getTotalElements())
                .as("下界高过最贵的商品就该 0 命中").isZero();

        // ⑥ 参数守卫：反区间与负价一律拒（不是静默当空结果）
        assertThatThrownBy(() -> esProductService.search(null, null, null, 0, 5, 0, hi, lo))
                .isInstanceOf(com.dev.mall.common.exception.ApiException.class)
                .hasMessageContaining("价格区间不合法");
        assertThatThrownBy(() -> esProductService.search(null, null, null, 0, 5, 0,
                new java.math.BigDecimal("-1"), null))
                .isInstanceOf(com.dev.mall.common.exception.ApiException.class)
                .hasMessageContaining("价格区间不合法");
    }

    @Test
    @DisplayName("批115：真 ES 放行线 —— from+size==10000 边界放行、超窗口转业务失败（改前是 ES 自己抛的裸 500）")
    void deepPageGuardMatchesRealEsWindow() {
        // 保证索引在位（本类用例执行顺序不定；importAll 幂等，与本类另一条同款用法）
        esProductService.importAll();

        // 边界：from=9900 + size=100 = 10000 ⇒ 真实 ES 的放行线，必须能返回（哪怕内容为空页）
        assertThat(esProductService.search("手机", 99, 100)).as("from+size==10000 落在 ES 放行线上").isNotNull();

        // 越界：from=10100 + size=100 = 10200 ⇒ 改前 ES 抛 Result window is too large（裸 500），改后业务失败
        assertThatThrownBy(() -> esProductService.search("手机", 101, 100))
                .isInstanceOf(com.dev.mall.common.exception.ApiException.class)
                .hasMessageContaining("翻页过深");
    }
}
