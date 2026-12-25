package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT2 商家商品与库存归属隔离（接口清单 M2-01~M2-11，负向用例 N05~N15）的集成判据。
 *
 * <p>覆盖三组必须同时成立的语义：
 * <ol>
 *   <li>商家面商品/库存接口一律按令牌里的 merchantId 过滤；A 读/改/删 B 的商品或 SKU、
 *       批量混入 B 的 id 都必须 404 且库里数据不变；</li>
 *   <li>商家创建时请求体伪造 merchantId 被忽略，修改时不能改归属；平台管理员看全部、可改全部、
 *       可在创建时显式指定归属；</li>
 *   <li>商品换商家受保护：有有效购物车或在途订单（父单 status 0/1/2）时平台也不能改归属；
 *       订单完成后放行。</li>
 * </ol>
 *
 * <p>夹具号段 995_1xx~995_6xx（避开 MT1 的 996_1xx 与现有 997_/998_ 段），一次性容器内建/删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt2-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "minio.bucketName=mall-it-mt2",
})
@AutoConfigureMockMvc
class MerchantProductIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt2-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MERCHANT_A = 995_101L;
    private static final long MERCHANT_B = 995_102L;
    private static final long USER_A = 995_201L;
    private static final long USER_B = 995_202L;
    private static final long PRODUCT_A = 995_301L;
    private static final long PRODUCT_A2 = 995_303L;
    private static final long PRODUCT_B = 995_302L;
    private static final long PRODUCT_PLATFORM = 995_304L;
    private static final long SKU_A = 995_401L;
    private static final long SKU_A2 = 995_403L;
    private static final long SKU_B = 995_402L;
    private static final long MEMBER_ID = 995_601L;
    private static final long CART_ID = 995_501L;
    private static final long ORDER_ID = 995_502L;
    private static final long ORDER_ITEM_ID = 995_503L;
    private static final long ADMIN_ID = 998_999_102L;

    private static final String USERNAME_A = "it_mt2_a";
    private static final String USERNAME_B = "it_mt2_b";
    private static final String PASSWORD_A = "it-mt2-pass-a";
    private static final String PASSWORD_B = "it-mt2-pass-b";
    private static final String CREATE_A_SN = "IT-MT2-CREATE-A";
    private static final String CREATE_P_SN = "IT-MT2-CREATE-P";

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        registry.add("minio.endpoint", AdminItMiddleware::minioEndpoint);
    }

    @BeforeEach
    void fixtures() throws Exception {
        removeFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT2-A', 'IT-MT2 商家A', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT2-B', 'IT-MT2 商家B', 1, NOW(), NOW())");
            String hashA = BCrypt.hashpw(PASSWORD_A);
            String hashB = BCrypt.hashpw(PASSWORD_B);
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + hashA + "', 'MT2 A', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + hashB + "', 'MT2 B', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title, merchant_id) VALUES "
                    + "(" + PRODUCT_A + ", 'IT-MT2-A-商品', 'IT-MT2-A-995301', 10.00, 100, 0, 1, 'it mt2 a', " + MERCHANT_A + "),"
                    + "(" + PRODUCT_A2 + ", 'IT-MT2-A2-商品', 'IT-MT2-A-995303', 20.00, 100, 0, 1, 'it mt2 a2', " + MERCHANT_A + "),"
                    + "(" + PRODUCT_B + ", 'IT-MT2-B-商品', 'IT-MT2-B-995302', 30.00, 100, 0, 1, 'it mt2 b', " + MERCHANT_B + "),"
                    + "(" + PRODUCT_PLATFORM + ", 'IT-MT2-P-平台商品', 'IT-MT2-P-995304', 40.00, 100, 0, 1, 'it mt2 p', 0)");
            s.execute("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES "
                    + "(" + SKU_A + ", " + PRODUCT_A + ", 'IT-MT2-SKU-A', 10.00, 10, 0),"
                    + "(" + SKU_A2 + ", " + PRODUCT_A2 + ", 'IT-MT2-SKU-A2', 20.00, 10, 0),"
                    + "(" + SKU_B + ", " + PRODUCT_B + ", 'IT-MT2-SKU-B', 30.00, 10, 0)");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        removeFixtures();
        StpMerchantUtil.logout(USER_A);
        StpMerchantUtil.logout(USER_B);
        StpUtil.logout(ADMIN_ID);
    }

    private static void removeFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM oms_order_item WHERE id = " + ORDER_ITEM_ID);
            s.execute("DELETE FROM oms_order WHERE id = " + ORDER_ID);
            s.execute("DELETE FROM oms_cart_item WHERE id IN (" + CART_ID + "," + (CART_ID + 1) + ")");
            s.execute("DELETE FROM pms_sku_stock WHERE id IN (" + SKU_A + "," + SKU_A2 + "," + SKU_B + ")");
            s.execute("DELETE FROM pms_product WHERE id IN (" + PRODUCT_A + "," + PRODUCT_A2 + "," + PRODUCT_B + "," + PRODUCT_PLATFORM + ")");
            s.execute("DELETE FROM pms_product WHERE product_sn IN ('" + CREATE_A_SN + "','" + CREATE_P_SN + "')");
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
        }
    }

    // ---------------- 读隔离 ----------------

    @Test
    @DisplayName("N05/N06/N11：商家列表/详情/简表只返回自己的商品，读 B 的商品 404")
    void merchantReadsOnlyOwnProducts() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);
        MvcResult list = mockMvc.perform(get("/merchant/product/list")
                        .param("pageSize", "100")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        JsonNode listBody = JSON.readTree(list.getResponse().getContentAsString());
        assertThat(listBody.get("code").asInt()).isEqualTo(200);
        JsonNode rows = listBody.get("data").get("list");
        List<Long> ids = new ArrayList<>();
        for (JsonNode row : rows) {
            ids.add(row.get("id").asLong());
            assertThat(row.get("merchantId").asLong())
                    .as("列表每一行都必须是当前商家；query 里伪造的 merchantId=B 不得生效")
                    .isEqualTo(MERCHANT_A);
        }
        assertThat(ids).contains(PRODUCT_A, PRODUCT_A2).doesNotContain(PRODUCT_B, PRODUCT_PLATFORM);

        MvcResult otherInfo = mockMvc.perform(get("/merchant/product/updateInfo/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherInfo.getResponse().getStatus()).isEqualTo(404);
        assertThat(JSON.readTree(otherInfo.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(404);
        assertThat(otherInfo.getResponse().getContentAsString()).contains("MERCHANT_RESOURCE_NOT_FOUND");

        MvcResult ownInfo = mockMvc.perform(get("/merchant/product/updateInfo/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(ownInfo.getResponse().getStatus()).isEqualTo(200);
        JsonNode ownData = JSON.readTree(ownInfo.getResponse().getContentAsString()).get("data");
        assertThat(ownData.get("id").asLong()).isEqualTo(PRODUCT_A);
        assertThat(ownData.get("merchantId").asLong()).isEqualTo(MERCHANT_A);

        MvcResult simple = mockMvc.perform(get("/merchant/product/simpleList")
                        .param("keyword", "IT-MT2")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(simple.getResponse().getStatus()).isEqualTo(200);
        JsonNode simpleData = JSON.readTree(simple.getResponse().getContentAsString()).get("data");
        List<Long> simpleIds = new ArrayList<>();
        for (JsonNode row : simpleData) {
            simpleIds.add(row.get("id").asLong());
        }
        assertThat(simpleIds).contains(PRODUCT_A).doesNotContain(PRODUCT_B, PRODUCT_PLATFORM);
    }

    // ---------------- 写隔离与创建归属 ----------------

    @Test
    @DisplayName("N07/N08/N09/N10：商家创建强制归属自己；改/删/批量混入他人商品一律 404 且库里不变")
    void merchantCreateUpdateAndBatchStatusAreOwnershipScoped() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);

        MvcResult create = mockMvc.perform(post("/merchant/product/create")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + CREATE_A_SN + "\",\"productSn\":\"" + CREATE_A_SN
                                + "\",\"price\":12.34,\"stock\":5,\"publishStatus\":0,\"deleteStatus\":0,\"merchantId\":"
                                + MERCHANT_B + "}"))
                .andReturn();
        assertThat(create.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(create.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE product_sn='" + CREATE_A_SN + "'"))
                .as("body 伪造 merchantId=B 必须被忽略，创建归属取令牌里的 A")
                .isEqualTo(MERCHANT_A);

        MvcResult otherUpdate = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"HACKED\"}"))
                .andReturn();
        assertThat(otherUpdate.getResponse().getStatus()).isEqualTo(404);
        assertThat(JSON.readTree(otherUpdate.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(404);
        assertThat(text("SELECT name FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo("IT-MT2-B-商品");

        MvcResult ownUpdate = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT2-A-新名\"}"))
                .andReturn();
        assertThat(ownUpdate.getResponse().getStatus()).isEqualTo(200);
        assertThat(text("SELECT name FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo("IT-MT2-A-新名");

        MvcResult changeOwner = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT2-A-不该改\",\"merchantId\":" + MERCHANT_B + "}"))
                .andReturn();
        assertThat(changeOwner.getResponse().getStatus()).isEqualTo(403);
        assertThat(changeOwner.getResponse().getContentAsString()).contains("MERCHANT_FORBIDDEN");
        assertThat(text("SELECT name FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo("IT-MT2-A-新名");
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo(MERCHANT_A);

        MvcResult mixedBatch = mockMvc.perform(post("/merchant/product/update/publishStatus")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", PRODUCT_A + "," + PRODUCT_B)
                        .param("publishStatus", "0"))
                .andReturn();
        assertThat(mixedBatch.getResponse().getStatus()).isEqualTo(404);
        assertThat(JSON.readTree(mixedBatch.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(404);
        assertThat(scalarLong("SELECT publish_status FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo(1L);
        assertThat(scalarLong("SELECT publish_status FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(1L);

        MvcResult otherDelete = mockMvc.perform(post("/merchant/product/update/deleteStatus")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", String.valueOf(PRODUCT_B))
                        .param("deleteStatus", "1"))
                .andReturn();
        assertThat(otherDelete.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT delete_status FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(0L);

        MvcResult ownPublish = mockMvc.perform(post("/merchant/product/update/publishStatus")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", String.valueOf(PRODUCT_A))
                        .param("publishStatus", "0"))
                .andReturn();
        assertThat(ownPublish.getResponse().getStatus()).isEqualTo(200);
        assertThat(scalarLong("SELECT publish_status FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo(0L);

        MvcResult ownDelete = mockMvc.perform(post("/merchant/product/update/deleteStatus")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", String.valueOf(PRODUCT_A2))
                        .param("deleteStatus", "1"))
                .andReturn();
        assertThat(ownDelete.getResponse().getStatus()).isEqualTo(200);
        assertThat(scalarLong("SELECT delete_status FROM pms_product WHERE id=" + PRODUCT_A2)).isEqualTo(1L);
    }

    // ---------------- SKU 隔离 ----------------

    @Test
    @DisplayName("N12/N13/N14：SKU 查询/改量/删除按商品归属过滤，A 动 B 的 SKU 404 且库里不变")
    void merchantSkuEndpointsAreOwnershipScoped() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);

        MvcResult otherList = mockMvc.perform(get("/merchant/sku/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherList.getResponse().getStatus()).isEqualTo(404);

        MvcResult ownList = mockMvc.perform(get("/merchant/sku/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(ownList.getResponse().getStatus()).isEqualTo(200);
        assertThat(ownList.getResponse().getContentAsString()).contains("IT-MT2-SKU-A");

        MvcResult otherUpdate = mockMvc.perform(post("/merchant/sku/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":" + SKU_B + ",\"skuCode\":\"IT-MT2-SKU-B\",\"price\":99.00,\"stock\":99}]"))
                .andReturn();
        assertThat(otherUpdate.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(10L);

        MvcResult ownUpdate = mockMvc.perform(post("/merchant/sku/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":" + SKU_A + ",\"skuCode\":\"IT-MT2-SKU-A\",\"price\":11.00,\"stock\":25}]"))
                .andReturn();
        assertThat(ownUpdate.getResponse().getStatus()).isEqualTo(200);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(25L);

        MvcResult otherDelete = mockMvc.perform(delete("/merchant/sku/delete/" + PRODUCT_B + "/" + SKU_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherDelete.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT COUNT(*) FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(1L);

        MvcResult ownDelete = mockMvc.perform(delete("/merchant/sku/delete/" + PRODUCT_A + "/" + SKU_A)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(ownDelete.getResponse().getStatus()).isEqualTo(200);
        assertThat(scalarLong("SELECT COUNT(*) FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(0L);
    }

    // ---------------- M2-11 上传 ----------------

    @Test
    @DisplayName("N15：匿名上传 401；商家上传对象 key 固定带自己的 merchantId 前缀，query 伪造他人 id 不生效")
    void merchantUploadUsesOwnMerchantPrefix() throws Exception {
        byte[] probe = probePng();
        MvcResult anonymous = mockMvc.perform(multipart("/merchant/minio/upload")
                        .file(new MockMultipartFile("file", "mt2-probe.png", "text/plain", probe)))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);

        String tokenA = login(USERNAME_A, PASSWORD_A);
        MvcResult upload = mockMvc.perform(multipart("/merchant/minio/upload")
                        .file(new MockMultipartFile("file", "mt2-probe.png", "text/plain", probe))
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(upload.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = JSON.readTree(upload.getResponse().getContentAsString());
        assertThat(body.get("code").asInt()).isEqualTo(200);
        String url = body.get("data").get("url").asText();
        assertThat(url).as("上传对象 key 必须带当前商家前缀，不能被 query 里的 merchantId=B 改走")
                .contains("/mall-it-mt2/merchant/" + MERCHANT_A + "/");

        // 商家面只暴露上传：/merchant/minio/delete 没有映射，商家令牌不能借此删桶内任意对象
        MvcResult merchantDelete = mockMvc.perform(post("/merchant/minio/delete")
                        .param("objectName", "20260101/probe.png")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(merchantDelete.getResponse().getStatus()).isEqualTo(404);

        // 参数校验失败（空文件）不能被 MerchantHttpStatusAdvice 落成 404，按 400 处理
        MvcResult emptyUpload = mockMvc.perform(multipart("/merchant/minio/upload")
                        .file(new MockMultipartFile("file", "empty.png", "text/plain", new byte[0]))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(emptyUpload.getResponse().getStatus()).isEqualTo(400);
    }

    // ---------------- 平台管理员不受限 ----------------

    @Test
    @DisplayName("平台管理员看全部/改全部，创建商品可显式指定商家")
    void platformAdminSeesAndEditsAllProducts() throws Exception {
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);

        MvcResult list = mockMvc.perform(get("/product/list")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("keyword", "IT-MT2")
                        .param("pageSize", "100"))
                .andReturn();
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        JsonNode rows = JSON.readTree(list.getResponse().getContentAsString()).get("data").get("list");
        List<Long> ids = new ArrayList<>();
        for (JsonNode row : rows) {
            ids.add(row.get("id").asLong());
        }
        assertThat(ids).contains(PRODUCT_A, PRODUCT_A2, PRODUCT_B, PRODUCT_PLATFORM);

        MvcResult info = mockMvc.perform(get("/product/updateInfo/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(info.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(info.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_B);

        MvcResult update = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT2-B-admin改\"}"))
                .andReturn();
        assertThat(update.getResponse().getStatus()).isEqualTo(200);
        assertThat(text("SELECT name FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo("IT-MT2-B-admin改");

        MvcResult create = mockMvc.perform(post("/product/create")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + CREATE_P_SN + "\",\"productSn\":\"" + CREATE_P_SN
                                + "\",\"price\":5.00,\"stock\":1,\"publishStatus\":0,\"deleteStatus\":0,\"merchantId\":"
                                + MERCHANT_B + "}"))
                .andReturn();
        assertThat(create.getResponse().getStatus()).isEqualTo(200);
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE product_sn='" + CREATE_P_SN + "'"))
                .isEqualTo(MERCHANT_B);
    }

    // ---------------- 换商家保护 ----------------

    @Test
    @DisplayName("换商家保护：有效购物车/在途订单存在时平台改归属被拒；订单完成后放行")
    void productMerchantChangeIsBlockedByActiveCartOrInFlightOrder() throws Exception {
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);

        update("INSERT INTO oms_cart_item (id, product_id, product_sku_id, member_id, quantity, delete_status) VALUES ("
                + CART_ID + ", " + PRODUCT_B + ", " + SKU_B + ", " + MEMBER_ID + ", 1, 0)");
        MvcResult blockedByCart = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantId\":" + MERCHANT_A + "}"))
                .andReturn();
        assertThat(JSON.readTree(blockedByCart.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(409);
        assertThat(blockedByCart.getResponse().getContentAsString()).contains("PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED");
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(MERCHANT_B);

        update("DELETE FROM oms_cart_item WHERE id=" + CART_ID);
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, delete_status, receiver_name, receiver_phone) "
                + "VALUES (" + ORDER_ID + ", " + MEMBER_ID + ", 'IT-MT2-ORDER-995502', NOW(), 1, 0, 'IT', '19900099550')");
        update("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_sku_id, product_price, product_quantity) "
                + "VALUES (" + ORDER_ITEM_ID + ", " + ORDER_ID + ", 'IT-MT2-ORDER-995502', " + PRODUCT_B + ", " + SKU_B + ", 30.00, 1)");
        MvcResult blockedByOrder = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantId\":" + MERCHANT_A + "}"))
                .andReturn();
        assertThat(JSON.readTree(blockedByOrder.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(409);
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(MERCHANT_B);

        update("UPDATE oms_order SET status=3 WHERE id=" + ORDER_ID);
        MvcResult allowed = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantId\":" + MERCHANT_A + "}"))
                .andReturn();
        assertThat(JSON.readTree(allowed.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(MERCHANT_A);
    }

    @Test
    @DisplayName("换商家保护边界：软删除或数量为 0 的购物车不算有效购物车，不阻断换商家")
    void softDeletedOrZeroQuantityCartDoesNotBlockMerchantChange() throws Exception {
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);
        update("INSERT INTO oms_cart_item (id, product_id, product_sku_id, member_id, quantity, delete_status) VALUES ("
                + CART_ID + ", " + PRODUCT_B + ", " + SKU_B + ", " + MEMBER_ID + ", 3, 1)");
        update("INSERT INTO oms_cart_item (id, product_id, product_sku_id, member_id, quantity, delete_status) VALUES ("
                + (CART_ID + 1) + ", " + PRODUCT_B + ", " + SKU_B + ", " + MEMBER_ID + ", 0, 0)");
        try {
            MvcResult result = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"merchantId\":" + MERCHANT_A + "}"))
                    .andReturn();
            assertThat(JSON.readTree(result.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(200);
            assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(MERCHANT_A);
        } finally {
            update("DELETE FROM oms_cart_item WHERE id IN (" + CART_ID + "," + (CART_ID + 1) + ")");
        }
    }

    @Test
    @DisplayName("换商家保护边界：待付款(0)/已发货(2)父单阻断，软删除父单不阻断")
    void orderStatusZeroAndTwoBlockButSoftDeletedParentDoesNot() throws Exception {
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, delete_status, receiver_name, receiver_phone) "
                + "VALUES (" + ORDER_ID + ", " + MEMBER_ID + ", 'IT-MT2-ORDER-995502', NOW(), 0, 0, 'IT', '19900099550')");
        update("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_sku_id, product_price, product_quantity) "
                + "VALUES (" + ORDER_ITEM_ID + ", " + ORDER_ID + ", 'IT-MT2-ORDER-995502', " + PRODUCT_B + ", " + SKU_B + ", 30.00, 1)");
        try {
            for (int status : new int[]{0, 2}) {
                update("UPDATE oms_order SET status=" + status + ", delete_status=0 WHERE id=" + ORDER_ID);
                MvcResult blocked = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                                .header("Authorization", "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"merchantId\":" + MERCHANT_A + "}"))
                        .andReturn();
                assertThat(JSON.readTree(blocked.getResponse().getContentAsString()).get("code").asInt())
                        .as("父单 status=%s 必须阻断换商家", status).isEqualTo(409);
                assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(MERCHANT_B);
            }
            update("UPDATE oms_order SET status=1, delete_status=1 WHERE id=" + ORDER_ID);
            MvcResult allowed = mockMvc.perform(post("/product/update/" + PRODUCT_B)
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"merchantId\":" + MERCHANT_A + "}"))
                    .andReturn();
            assertThat(JSON.readTree(allowed.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(200);
            assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(MERCHANT_A);
        } finally {
            update("DELETE FROM oms_order_item WHERE id=" + ORDER_ITEM_ID);
            update("DELETE FROM oms_order WHERE id=" + ORDER_ID);
            update("DELETE FROM oms_cart_item WHERE id=" + (CART_ID + 1));
        }
    }

    // ---------------- helpers ----------------

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as("fixture login %s", username).isEqualTo(200);
        return JSON.readTree(result.getResponse().getContentAsString()).get("data").get("token").asText();
    }

    private static byte[] probePng() {
        byte[] probe = new byte[64];
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < signature.length; i++) {
            probe[i] = (byte) signature[i];
        }
        for (int i = signature.length; i < probe.length; i++) {
            probe[i] = (byte) (i * 7 + 1);
        }
        return probe;
    }

    private static void update(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long scalarLong(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String text(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
