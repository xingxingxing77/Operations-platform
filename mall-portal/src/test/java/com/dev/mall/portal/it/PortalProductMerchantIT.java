package com.dev.mall.portal.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * B-MT2 门户商品展示的商家字段：/product/search 与 /product/detail/{id} 必须返回
 * merchantId 与 merchantName（merchant_id=0 的存量商品展示为「平台自营」）。
 *
 * <p>夹具 994_1xx/994_3xx 号段，建在一次性 MySQL 容器里，@AfterEach 删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt2-portal-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class PortalProductMerchantIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt2-portal-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MERCHANT_A = 994_101L;
    private static final long PRODUCT_A = 994_301L;
    private static final long PRODUCT_PLATFORM = 994_302L;
    private static final String NAME_A = "IT-MT2-门户-商家A商品";
    private static final String NAME_PLATFORM = "IT-MT2-门户-平台商品";

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void seed() {
        clean();
        MallMysqlContainer.update(
                "INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES ("
                        + MERCHANT_A + ", 'IT-MT2-PORTAL-A', 'IT-MT2 门户商家A', 1, NOW(), NOW())",
                "INSERT INTO pms_product (id, product_sn, name, price, publish_status, delete_status, sale, stock, sort, product_attribute_category_id, product_category_id, merchant_id) VALUES ("
                        + PRODUCT_A + ", 'IT-MT2-P-994301', '" + NAME_A + "', 199.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_A + "),"
                        + "(" + PRODUCT_PLATFORM + ", 'IT-MT2-P-994302', '" + NAME_PLATFORM + "', 299.00, 1, 0, 0, 100, 0, 1, 7, 0)");
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update(
                "DELETE FROM pms_product WHERE id IN (" + PRODUCT_A + "," + PRODUCT_PLATFORM + ")",
                "DELETE FROM ums_merchant WHERE id=" + MERCHANT_A);
    }

    @Test
    @DisplayName("搜索返回 merchantId 与 merchantName；merchant_id=0 显示平台自营")
    void portalSearchReturnsMerchantIdAndName() throws Exception {
        String body = mockMvc.perform(get("/product/search")
                        .param("keyword", "IT-MT2-门户")
                        .param("pageSize", "10"))
                .andReturn().getResponse().getContentAsString();
        JsonNode root = JSON.readTree(body);
        assertThat(root.get("code").asInt()).isEqualTo(200);
        JsonNode list = root.get("data").get("list");
        JsonNode a = null;
        JsonNode platform = null;
        for (JsonNode row : list) {
            if (row.get("id").asLong() == PRODUCT_A) {
                a = row;
            }
            if (row.get("id").asLong() == PRODUCT_PLATFORM) {
                platform = row;
            }
        }
        assertThat(a).as("阳性对照：商家商品必须被搜索命中").isNotNull();
        assertThat(a.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(a.get("merchantName").asText()).isEqualTo("IT-MT2 门户商家A");
        assertThat(platform).as("阳性对照：平台自营商品必须被搜索命中").isNotNull();
        assertThat(platform.get("merchantId").asLong()).isEqualTo(0L);
        assertThat(platform.get("merchantName").asText()).isEqualTo("平台自营");
    }

    @Test
    @DisplayName("商品详情 product 对象返回 merchantId 与 merchantName")
    void portalDetailReturnsMerchantIdAndName() throws Exception {
        String body = mockMvc.perform(get("/product/detail/" + PRODUCT_A))
                .andReturn().getResponse().getContentAsString();
        JsonNode root = JSON.readTree(body);
        assertThat(root.get("code").asInt()).isEqualTo(200);
        JsonNode product = root.get("data").get("product");
        assertThat(product.get("id").asLong()).isEqualTo(PRODUCT_A);
        assertThat(product.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(product.get("merchantName").asText()).isEqualTo("IT-MT2 门户商家A");

        String platformBody = mockMvc.perform(get("/product/detail/" + PRODUCT_PLATFORM))
                .andReturn().getResponse().getContentAsString();
        JsonNode platformProduct = JSON.readTree(platformBody).get("data").get("product");
        assertThat(platformProduct.get("merchantId").asLong()).isEqualTo(0L);
        assertThat(platformProduct.get("merchantName").asText()).isEqualTo("平台自营");
    }
}
