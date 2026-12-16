package com.dev.mall.search.it;

import com.dev.mall.search.dao.EsProductDao;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * ES 链路集成测试：把商品全量导入与检索高亮的行为固化成自动化用例（此前只能靠手工 curl 验证）。
 *
 * <p>依赖由 Testcontainers 拉起的独立 MySQL 与独立 ES（{@link SearchItMiddleware}），
 * 与共享的 mall-mysql / mall-es 完全隔离，不会向共享库写任何数据。
 *
 * <p>本类只固化既有导入与检索行为，不覆盖商品写库后的 ES/DB 实时同步（那是独立的链路，不在这里验证）。
 */
@Tag("integration")
@ActiveProfiles("it") // 若用 dev profile，application-dev.yml 里没有 optional: 前缀的 nacos 配置导入会在本机无 nacos 时直接失败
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
        SearchItMiddleware.register(registry);
        // 该配置在 application.yml 里引用 ${MALL_INTERNAL_TOKEN} 且无默认值（缺失即启动失败），测试自备一枚占位值
        registry.add("mall.internal.token", () -> "it-only-internal-token");
        // 默认一批 200 条时全量导入只会产生一批，压到 5 才能真实走到多批分批的路径
        registry.add("search.import.batch-size", () -> "5");
    }

    @Autowired
    private EsProductService esProductService;

    @Autowired
    private EsProductRepository esProductRepository;

    @Autowired
    private EsProductDao esProductDao;

    private static final ObjectMapper JSON = new ObjectMapper();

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
     * AI 检索路径（/aiSearch）展开商品时调用 {@link EsProductService#highlightByIds}。
     * 它此前用裸 {@code findAllById}，导致同一个搜索页匿名检索有高亮、走 AI 路径时没有高亮。
     *
     * <p>高亮是 ES 分析器的产物，Java 侧拼不出来，只能对真实 ES 验证。因此这里同时固定三点：
     * 给定的 id 确实取回文档；关键词命中时高亮带 {@code <em>} 标记；换一个文档里不存在的词则没有高亮。
     * 最后一点是前两点的反向对照，排除"高亮非空"这类恒真断言。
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
     * 价格区间过滤的行为测试。只能在真实 ES 上验证：区间子句写错形态（字段未映射成数值、
     * range 没放进 filter 子句、term 与 range 各调一次 withFilter 导致后者覆盖前者）
     * 在单测里全都看不出来，表现只会是 0 命中。
     *
     * <p>预期值一律从同一台容器的 MySQL 现算，不写死价格；
     * 每条区间断言都配一条不带区间的对照断言，否则"命中数相等"可能只是两边都为零。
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

        // ③ 全区间不丢条（对照：区间放到最大应当等于不带区间的总数）
        assertThat(esProductService.search(null, null, null, 0, 100, 0, lo, hi).getTotalElements())
                .as("最宽区间不筛掉任何东西").isEqualTo(published);

        // ④ 与品牌 term 的合并：若 term 与 range 各调一次 withFilter，后一次会把前一次整条覆盖掉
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

    @Test
    @DisplayName("B-MT2：搜索文档带 merchantId/merchantName（商家=店名，merchant_id=0=平台自营）")
    void importedDocumentsCarryMerchantIdAndName() {
        final long merchantId = 994_201L;
        final long productId = 994_401L;
        SearchItMiddleware.update("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) "
                + "VALUES (" + merchantId + ", 'IT-MT2-SEARCH-A', 'IT-MT2 搜索店铺', 1, NOW(), NOW())");
        try {
            SearchItMiddleware.update("INSERT INTO pms_product (id, product_sn, name, price, stock, delete_status, publish_status, merchant_id) "
                    + "VALUES (" + productId + ", 'IT-MT2-S-994401', 'IT-MT2 自动化测试耳机', 9.90, 10, 0, 1, " + merchantId + ")");
            EsProduct doc = esProductService.create(productId);
            assertThat(doc).as("create 把商家商品写进了 ES").isNotNull();
            JsonNode node = JSON.valueToTree(doc);
            assertThat(node.path("merchantId").asLong()).isEqualTo(merchantId);
            assertThat(node.path("merchantName").asText()).isEqualTo("IT-MT2 搜索店铺");

            Page<EsProduct> page = esProductService.search("耳机", null, null, 0, 50, 0, null, null);
            EsProduct hit = page.getContent().stream()
                    .filter(p -> Long.valueOf(productId).equals(p.getId())).findFirst().orElse(null);
            assertThat(hit).as("阳性对照：新导入的商家商品必须被关键词搜到").isNotNull();
            JsonNode hitNode = JSON.valueToTree(hit);
            assertThat(hitNode.path("merchantName").asText()).isEqualTo("IT-MT2 搜索店铺");

            long platformId = Long.parseLong(SearchItMiddleware.scalarString(
                    "SELECT id FROM pms_product WHERE delete_status=0 AND publish_status=1 AND merchant_id=0 ORDER BY id LIMIT 1"));
            JsonNode platformNode = JSON.valueToTree(esProductDao.getAllEsProductList(platformId).get(0));
            assertThat(platformNode.path("merchantId").asLong()).isEqualTo(0L);
            assertThat(platformNode.path("merchantName").asText()).isEqualTo("平台自营");

            // 脏归属：merchant_id 非 0 但商家行缺失，不能用“平台自营”冒充；与门户侧「未知商家」同口径
            final long orphanProductId = 994_402L;
            SearchItMiddleware.update("INSERT INTO pms_product (id, product_sn, name, price, stock, delete_status, publish_status, merchant_id) "
                    + "VALUES (" + orphanProductId + ", 'IT-MT2-S-994402', 'IT-MT2 孤儿归属商品', 9.90, 10, 0, 1, 987654)");
            try {
                JsonNode orphanNode = JSON.valueToTree(esProductDao.getAllEsProductList(orphanProductId).get(0));
                assertThat(orphanNode.path("merchantId").asLong()).isEqualTo(987654L);
                assertThat(orphanNode.path("merchantName").asText()).isEqualTo("未知商家");
            } finally {
                SearchItMiddleware.update("DELETE FROM pms_product WHERE id=" + orphanProductId);
            }
        } finally {
            esProductService.delete(productId);
            SearchItMiddleware.update("DELETE FROM pms_product WHERE id=" + productId);
            SearchItMiddleware.update("DELETE FROM ums_merchant WHERE id=" + merchantId);
        }
    }
}
