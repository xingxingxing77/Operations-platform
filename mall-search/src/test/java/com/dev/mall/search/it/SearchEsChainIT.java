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

        Page<EsProduct> page = esProductService.search("耳机", null, null, 0, 5, 0);
        EsProduct hit = page.getContent().stream().filter(p -> targetId.equals(p.getId())).findFirst().orElse(null);
        assertThat(hit).as("阳性对照：关键词必须命中这条文档，否则「没有 <script>」只是因为没搜到").isNotNull();

        String highlightName = ((EsProductVO) hit).getHighlightName();
        assertThat(highlightName).as("高亮片段带回了 <em> 标记").contains("<em>");
        assertThat(highlightName).doesNotContain("<script>").doesNotContain("alert(1)<");
        assertThat(highlightName).as("其余标签整体转义后回显").contains("&lt;script&gt;");
    }
}
