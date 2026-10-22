package com.dev.mall.it;

import com.dev.mall.common.security.InternalAuthInterceptor;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SKU 显式删除入口的守卫测试：内部接口 {@code DELETE /internal/product/{pid}/sku/{id}} 与页面走的
 * {@code DELETE /sku/delete/{pid}/{skuId}} 两段路由，共用 {@code PmsSkuStockService.deleteSku}。
 *
 * <p>与 {@code ProductUpdateGuardIT} 分工互补、互不覆盖：那边钉的是「{@code /product/update} 的
 * payload 里少一行 ⇒ 不删」，本类钉的是「明确点名删 ⇒ 真删，但只删点名的那一行，
 * 且在途锁定 / 账面异常的行删不掉」。
 *
 * <p>夹具自建在 99.8 万号段，不碰种子商品 27（它名下 sku 98/102 挂着 {@code lock_stock=-24}/-8
 * 的历史脏数据，那些行只能靠只读对账接口暴露）；刻意造一条 {@code lock_stock} 为 NULL 的行，
 * 用来把 {@code IFNULL} 的三值逻辑钉住（NULL 表示没人在锁货，应允许删）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b22-sku-delete-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 登录夹具：本类请求默认带已登录 token（业务断言不受登录鉴权改动影响）
class SkuDeleteGuardIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b22-" + UUID.randomUUID();
    private static final String TOKEN = "it-b22-sku-delete-placeholder-not-a-secret";

    private static final long PRODUCT = 998_001L;
    private static final long OTHER_PRODUCT = 998_002L;
    private static final long NO_SUCH_PRODUCT = 998_900L;
    private static final long SKU_IDLE = 998_101L;
    private static final long SKU_SIBLING = 998_102L;
    private static final long SKU_LOCKED = 998_103L;
    private static final long SKU_NEG_LOCK = 998_104L;
    private static final long SKU_NULL_LOCK = 998_105L;
    private static final long SKU_OF_OTHER_PRODUCT = 998_201L;
    private static final long NO_SUCH_SKU = 998_999L;
    private static final String ALL_SKU_IDS = SKU_IDLE + "," + SKU_SIBLING + "," + SKU_LOCKED + ","
            + SKU_NEG_LOCK + "," + SKU_NULL_LOCK + "," + SKU_OF_OTHER_PRODUCT;

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixture() {
        removeFixtures();
        update(
                "INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                        + " VALUES (" + PRODUCT + ", 'IT-B22-probe', 'IT-SN-998001', 99.00, 500, 0, 1, 'it fixture'),"
                        + " (" + OTHER_PRODUCT + ", 'IT-B22-other', 'IT-SN-998002', 99.00, 100, 0, 1, 'it fixture')",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES"
                        + " (" + SKU_IDLE + ", " + PRODUCT + ", 'IT-SKU-IDLE', 99.00, 10, 0),"
                        + " (" + SKU_SIBLING + ", " + PRODUCT + ", 'IT-SKU-SIBLING', 99.00, 20, 0),"
                        + " (" + SKU_LOCKED + ", " + PRODUCT + ", 'IT-SKU-LOCKED', 99.00, 30, 3),"
                        + " (" + SKU_NEG_LOCK + ", " + PRODUCT + ", 'IT-SKU-NEGLOCK', 99.00, 10, -5),"
                        // lock_stock 可空：NULL 是「没人在锁货」，IFNULL 漏掉的话这行会静默删不掉
                        + " (" + SKU_NULL_LOCK + ", " + PRODUCT + ", 'IT-SKU-NULLLOCK', 99.00, 40, NULL),"
                        + " (" + SKU_OF_OTHER_PRODUCT + ", " + OTHER_PRODUCT + ", 'IT-SKU-OTHER', 99.00, 5, 0)");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("前置：本商品下必须是 5 条 SKU").isEqualTo(5);
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_OF_OTHER_PRODUCT))
                .as("前置：另一个商品下 1 条 SKU（跨商品点名用）").isEqualTo(1);
    }

    @AfterEach
    void removeFixtures() {
        update("DELETE FROM pms_sku_stock WHERE id IN (" + ALL_SKU_IDS + ")",
                "DELETE FROM pms_product WHERE id IN (" + PRODUCT + "," + OTHER_PRODUCT + ")");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id >= 998000"))
                .as("本类不得留下 SKU 残留").isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_product WHERE id >= 998000"))
                .as("本类不得留下商品残留").isZero();
    }

    /** 发一次删除请求；失败响应也是 HTTP 200 + body code，所以 HTTP 码与 body code 都要读。 */
    private String callDelete(String uri, boolean withToken) throws Exception {
        var request = delete(uri);
        if (withToken) {
            request = request.header(InternalAuthInterceptor.HEADER, TOKEN);
        }
        return mockMvc.perform(request).andReturn().getResponse().getContentAsString();
    }

    private String codeOf(String body) {
        return String.valueOf(JsonPath.<Integer>read(body, "$.code"));
    }

    private static void update(String... statements) {
        try (java.sql.Connection c = AdminItMiddleware.connect();
             java.sql.Statement s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(sql);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("夹具 SQL 失败: " + e.getMessage(), e);
        }
    }

    private static long count(String sql) {
        try (java.sql.Connection c = AdminItMiddleware.connect();
             java.sql.Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    private static String one(String sql) {
        try (java.sql.Connection c = AdminItMiddleware.connect();
             java.sql.Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    @Test
    @DisplayName("判据1：点名删一条 ⇒ 只有那行消失，兄弟行与商品账面一行不动；不存在的/别家的 id 被拒且零变化")
    void namedDeleteRemovesExactlyThatRow() throws Exception {
        String body = callDelete("/internal/product/" + PRODUCT + "/sku/" + SKU_IDLE, true);
        assertThat(codeOf(body)).as("删除成功应回 200 档，实际 body=" + body).isEqualTo("200");
        assertThat(JsonPath.<Integer>read(body, "$.data")).as("受影响行数必须恰好 1").isEqualTo(1);

        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_IDLE))
                .as("🔴 阳性对照：点名的那行真被删了（缺了它，下面的「兄弟行还在」可能只是这条链路压根没动库）")
                .isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("🔴 只删点名的 1 条 ⇒ 其余 4 条一行不少").isEqualTo(4);
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .as("兄弟行连账面数字都不许被顺手改写").isEqualTo("30/3");
        assertThat(one("SELECT CONCAT(name,'/',stock) FROM pms_product WHERE id = " + PRODUCT))
                .as("商品头与总库存不受影响").isEqualTo("IT-B22-probe/500");

        // 反向用例 A：不存在的 SKU id
        String missing = callDelete("/internal/product/" + PRODUCT + "/sku/" + NO_SUCH_SKU, true);
        assertThat(codeOf(missing)).as("不存在的 id 不许拿到 200 档，body=" + missing).isEqualTo("500");
        assertThat(JsonPath.<String>read(missing, "$.message")).contains("不存在");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("被拒之后行数零变化").isEqualTo(4);

        // 反向用例 B：拿本商品的路径去删别家商品的 SKU（跨商品点名）
        String foreign = callDelete("/internal/product/" + PRODUCT + "/sku/" + SKU_OF_OTHER_PRODUCT, true);
        assertThat(codeOf(foreign)).as("别家 SKU 不许删，body=" + foreign).isEqualTo("500");
        assertThat(JsonPath.<String>read(foreign, "$.message")).contains("不属于商品");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_OF_OTHER_PRODUCT))
                .as("🔴 跨商品点名之后，那一行必须还在，且归属没被改写").isEqualTo(1);
        assertThat(one("SELECT product_id FROM pms_sku_stock WHERE id = " + SKU_OF_OTHER_PRODUCT))
                .isEqualTo(String.valueOf(OTHER_PRODUCT));

        // 反向用例 C：不存在的商品
        String noProduct = callDelete("/internal/product/" + NO_SUCH_PRODUCT + "/sku/" + SKU_SIBLING, true);
        assertThat(codeOf(noProduct)).as("商品不存在时不许删，body=" + noProduct).isEqualTo("500");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_SIBLING))
                .as("被拒之后 SKU 还在").isEqualTo(1);
    }

    @Test
    @DisplayName("判据2：lock_stock>0（在途订单锁着货）与账面异常行 ⇒ 拒绝且一行都没少；NULL 锁量则允许删")
    void inFlightAndAnomalyRowsCannotBeDeleted() throws Exception {
        String locked = callDelete("/internal/product/" + PRODUCT + "/sku/" + SKU_LOCKED, true);
        assertThat(codeOf(locked)).as("在途锁定的 SKU 不许删，body=" + locked).isEqualTo("500");
        assertThat(JsonPath.<String>read(locked, "$.message")).as("要说清是锁定挡下的").contains("锁定库存 3");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .as("🔴 被拒之后这一行必须还在（资损向：删了就等于把在途订单的货变没）").isEqualTo(1);
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .isEqualTo("30/3");

        String neg = callDelete("/internal/product/" + PRODUCT + "/sku/" + SKU_NEG_LOCK, true);
        assertThat(codeOf(neg)).as("账面异常行（lock_stock<0）不许从这个入口移出库里，body=" + neg).isEqualTo("500");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_NEG_LOCK))
                .as("🔴 只读对账要暴露的证据行必须还在").isEqualTo(1);
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_NEG_LOCK))
                .isEqualTo("10/-5");

        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("两次被拒 ⇒ 5 条一行没少").isEqualTo(5);

        // 正向对照：同一套守卫下，lock_stock 为 NULL 与 =0 的正常行确实删得掉
        String nullLock = callDelete("/internal/product/" + PRODUCT + "/sku/" + SKU_NULL_LOCK, true);
        assertThat(codeOf(nullLock)).as("lock_stock 为 NULL = 没人在锁货，应允许删，body=" + nullLock).isEqualTo("200");
        String idle = callDelete("/internal/product/" + PRODUCT + "/sku/" + SKU_IDLE, true);
        assertThat(codeOf(idle)).isEqualTo("200");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("删掉 NULL 与 0 这两条之后剩 3 条").isEqualTo(3);
    }

    @Test
    @DisplayName("判据3：内部路由无凭据拿不到 2xx；页面走的那条路由没有绕过同一套 WHERE 守卫")
    void internalRouteNeedsTokenAndUiRouteSharesTheSameGuard() throws Exception {
        mockMvc.perform(delete("/internal/product/" + PRODUCT + "/sku/" + SKU_IDLE))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/internal/product/" + PRODUCT + "/sku/" + SKU_SIBLING)
                        .header(InternalAuthInterceptor.HEADER, "wrong-" + TOKEN))
                .andExpect(status().isUnauthorized());

        // 页面路由（mall-admin 自身无登录鉴权，与 /sku/update 属同一暴露面）
        String uiIdle = callDelete("/sku/delete/" + PRODUCT + "/" + SKU_IDLE, false);
        assertThat(codeOf(uiIdle)).as("UI 路由不带内部凭据也应可用，body=" + uiIdle).isEqualTo("200");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_IDLE)).isZero();

        String uiLocked = callDelete("/sku/delete/" + PRODUCT + "/" + SKU_LOCKED, false);
        assertThat(codeOf(uiLocked)).as("🔴 换一条路也不能绕过锁定守卫，body=" + uiLocked).isEqualTo("500");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("除点名的 1 条外其余 4 条不受影响").isEqualTo(4);
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .isEqualTo(1);
    }
}
