package com.dev.mall.it;

import com.dev.mall.dao.PmsSkuStockDao;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.service.PmsSkuStockService;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批336 那句 SQL 守卫的真库证明（批338 补的那格 🟡）。
 *
 * <p>要证的只有一件事：{@code PmsSkuStockDao#updateList} 里
 * {@code stock = IF(VALUES(stock) >= IFNULL(lock_stock,0), VALUES(stock), stock)} 在**真 MySQL** 上成立 ——
 * 门禁档没有容器，那句表达式评估不了，所以批336 只能把它标 🟡（Java 侧写后回读那一支有变异证明 M4，
 * 但它挡的是「没生效要说清楚」，挡不了账面本身）。
 *
 * <p>🔴 与同族两类的分工：{@code SkuDeleteGuardIT}（批22）钉删除侧的 WHERE 守卫，
 * {@code ProductUpdateGuardIT}（批15）钉 {@code /product/update} 的「少一行不等于删」，
 * 本类钉**改库存**这一支：在途锁货时写不进去，且写不进去之后 {@code stock >= lock_stock} 这个不变量仍成立。
 *
 * <p>夹具自建在 99.7 万段（⛔ 不碰种子商品 27 的 sku 98/102 —— 那两行 {@code -24}/{@code -8} 是改前无守卫 SQL 的一手证据）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b338-sku-stock-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class SkuStockLockGuardIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b338-" + UUID.randomUUID();

    private static final long PRODUCT = 997_001L;
    private static final long SKU_LOCKED = 997_101L;   // stock=10, lock_stock=7 ⇒ 只能写 >=7
    private static final long SKU_IDLE = 997_102L;     // stock=10, lock_stock=0
    private static final long SKU_NULL = 997_103L;     // stock=10, lock_stock=NULL（三值逻辑那一坑）
    private static final long SKU_ANOMALY = 997_104L;  // stock=5, lock_stock=9 ⇒ 造出来的异常行，用来证判据是活的
    private static final String ALL_IDS = SKU_LOCKED + "," + SKU_IDLE + "," + SKU_NULL + "," + SKU_ANOMALY;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PmsSkuStockDao skuStockDao;
    @Autowired
    private PmsSkuStockService skuStockService;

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
                        + " VALUES (" + PRODUCT + ", 'IT-B338-probe', 'IT-SN-997001', 99.00, 30, 0, 1, 'it fixture')",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES"
                        + " (" + SKU_LOCKED + ", " + PRODUCT + ", 'IT-SKU-LOCKED', 99.00, 10, 7),"
                        + " (" + SKU_IDLE + ", " + PRODUCT + ", 'IT-SKU-IDLE', 99.00, 10, 0),"
                        + " (" + SKU_NULL + ", " + PRODUCT + ", 'IT-SKU-NULL', 99.00, 10, NULL),"
                        + " (" + SKU_ANOMALY + ", " + PRODUCT + ", 'IT-SKU-ANOMALY', 99.00, 5, 9)");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT))
                .as("前置：4 条 SKU").isEqualTo(4);
        // 阳性对照（必须先有）：没有它，下面那句「异常行数为 0」可以是空匹配
        assertThat(anomalyCount()).as("前置：夹具里必须真有 1 条 stock<lock_stock 的异常行，否则判据4 是空匹配").isEqualTo(1);
    }

    @AfterEach
    void removeFixtures() {
        update("DELETE FROM pms_sku_stock WHERE id IN (" + ALL_IDS + ")",
                "DELETE FROM pms_product WHERE id = " + PRODUCT);
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE id BETWEEN 997000 AND 997999"))
                .as("本类不得留下 SKU 残留").isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_product WHERE id BETWEEN 997000 AND 997999"))
                .as("本类不得留下商品残留").isZero();
    }

    private static PmsSkuStock submitted(long id, int stock, String price) {
        PmsSkuStock row = new PmsSkuStock();
        row.setId(id);
        row.setProductId(PRODUCT);
        row.setSkuCode("IT-SKU-" + id);
        row.setPrice(new BigDecimal(price));
        row.setStock(stock);
        row.setLowStock(1);
        row.setPic("it-pic");
        row.setSale(0);
        row.setSpData("{}");
        return row;
    }

    /** 只走 DAO：把「IF(...) 那一支」与 Java 前置校验分开证（分开才有归属，混在服务里分不清谁挡的）。 */
    private void daoWriteOnly(PmsSkuStock row) {
        skuStockDao.updateList(List.of(row));
    }

    private long anomalyCount() {
        return count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT
                + " AND IFNULL(stock,0) < IFNULL(lock_stock,0)");
    }

    @Test
    @DisplayName("判据1：真 MySQL 上，低于 lock_stock 的改量写不进去（stock 保持原值），且价格那一列照写 —— 证明是 IF 挡的，不是整句失败")
    void daoWriteBelowLockedStockIsRefusedByTheSqlItself() {
        daoWriteOnly(submitted(SKU_LOCKED, 5, "88.00"));

        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .as("🔴 stock 必须还是 10（IF 的失败方向是保持原值；写进去就是 5/7 的负可售）").isEqualTo("10/7");
        assertThat(one("SELECT price FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .as("阳性对照：这一行确实被 UPDATE 命中过（价格变了）⇒ 上面那个 10/7 不是「语句压根没执行」")
                .isEqualTo("88.00");
    }

    @Test
    @DisplayName("判据2（阳性对照）：同一句在合法值上照写 —— 挡的只是低于锁定量的那一档")
    void daoWriteAtOrAboveLockedStockGoesThrough() {
        daoWriteOnly(submitted(SKU_LOCKED, 7, "66.00"));
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .as("恰好等于锁定量是允许的（可售 0，账面不坏）").isEqualTo("7/7");

        daoWriteOnly(submitted(SKU_IDLE, 3, "66.00"));
        assertThat(one("SELECT stock FROM pms_sku_stock WHERE id = " + SKU_IDLE)).isEqualTo("3");
    }

    @Test
    @DisplayName("判据3：lock_stock 为 NULL 按 0 计（IFNULL）；异常行（lock>stock）不因为「本来就坏」而被改得更坏")
    void nullLockAndPreAnomalousRows() {
        daoWriteOnly(submitted(SKU_NULL, 2, "77.00"));
        assertThat(one("SELECT CONCAT(stock,'/',IFNULL(lock_stock,-1)) FROM pms_sku_stock WHERE id = " + SKU_NULL))
                .as("NULL = 没人在锁货 ⇒ IFNULL 漏掉的话这行会静默写不进去").isEqualTo("2/-1");

        daoWriteOnly(submitted(SKU_ANOMALY, 3, "77.00"));
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_ANOMALY))
                .as("3 < lock_stock=9 ⇒ 保持原值 5/9，⛔ 不许把已坏的行推得更坏").isEqualTo("5/9");
    }

    @Test
    @DisplayName("判据4：DAO 这一层写完之后，本商品下异常行仍然是夹具那一枚（后台改量没有新增任何负可售）")
    void adminWritesCannotCreateNewAnomalies() {
        daoWriteOnly(submitted(SKU_LOCKED, 5, "99.00"));
        daoWriteOnly(submitted(SKU_IDLE, 0, "99.00"));
        daoWriteOnly(submitted(SKU_NULL, 1, "99.00"));

        assertThat(anomalyCount())
                .as("🔴 三次改量之后异常行数 = 前置那一行（=1）⇒ 新增 0 行").isEqualTo(1);
    }

    @Test
    @DisplayName("判据5：走服务口（/sku/update）时非法改量被 Java 前置校验挡下并报出「已锁定数量」，账面零变化")
    void serviceLevelEditIsRejectedBeforeAnyWrite() throws Exception {
        String body = mockMvc.perform(post("/sku/update/" + PRODUCT)
                        .contentType("application/json")
                        .content("[{\"id\":" + SKU_LOCKED + ",\"skuCode\":\"IT-SKU-" + SKU_LOCKED
                                + "\",\"price\":99.00,\"stock\":5,\"lowStock\":1,\"pic\":\"p\",\"sale\":0,\"spData\":\"{}\"}]"))
                .andReturn().getResponse().getContentAsString();
        Object code = JsonPath.read(body, "$.code");
        Object message = JsonPath.read(body, "$.message");
        assertThat(String.valueOf(code))
                .as("服务口应回业务失败档，body=" + body).isEqualTo("500");
        assertThat(String.valueOf(message)).contains("库存不能小于已锁定数量 7");
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_LOCKED))
                .as("前置校验排在写之前 ⇒ 一行都没动").isEqualTo("10/7");
    }

    @Test
    @DisplayName("判据6：整批的前置校验排在任何写之前 —— 一条非法 ⇒ 同批合法那条也不留下半套（价格/库存全是原值）")
    void serviceRollbackLeavesNoHalfWrite() {
        // 两条 SKU 一起提交：第一条合法、第二条非法 ⇒ 前置校验必须整笔拒（改前会留下第一条的价格已写、库存未写）
        assertThatThrownBy(() -> skuStockService.update(PRODUCT, List.of(
                submitted(SKU_IDLE, 4, "55.00"),
                submitted(SKU_LOCKED, 1, "55.00"))))
                .hasMessageContaining("库存不能小于已锁定数量");

        assertThat(one("SELECT price FROM pms_sku_stock WHERE id = " + SKU_IDLE))
                .as("🔴 同批里合法那条也不能留下半套（价格必须是夹具的 99.00）").isEqualTo("99.00");
        assertThat(one("SELECT stock FROM pms_sku_stock WHERE id = " + SKU_IDLE)).isEqualTo("10");
    }

    /**
     * 判据7（批349 · E 段「SKU>100 时弹窗恒失败」的锁扣）：`/sku/update/{pid}` 的**单次条数上限 100**
     * 是用户拍板过的安全阈值（`docs/security-review.md:184`「后台单次 SKU 上限 100」）——
     * 它就是「编辑货品信息」弹窗在 SKU 数 >100 时保存恒失败的那个 100 门（前端一把 POST 全量、服务端整单拒）。
     * 本格把门的**两侧边界**钉死：恰好 100 条必须能过数量门（停在逐条校验 ⇒ 不是恒拒），101 条必须一律拒且点名上限。
     * ⛔ 上限值本身是拍板件，别在本格或实现里"顺手"调它 —— 前端要支持 >100 的正确做法是**分片发送**（admin-web 批116）。
     */
    @Test
    @DisplayName("判据7：单次条数上限门的两侧 —— 100 条过门停在逐条校验、101 条一律拒并点名「上限 100 条」")
    void perRequestSkuCapBoundaryBothSides() throws Exception {
        String body100 = mockMvc.perform(post("/sku/update/" + PRODUCT)
                        .contentType("application/json").content(rowsJson(100)))
                .andReturn().getResponse().getContentAsString();
        Object message100 = JsonPath.read(body100, "$.message");
        assertThat(String.valueOf(message100))
                .as("恰好 100 条不许被数量门拦下（停在逐条校验即证明过门），body=" + body100)
                .contains("SKU 不存在").doesNotContain("上限 100 条");

        String body101 = mockMvc.perform(post("/sku/update/" + PRODUCT)
                        .contentType("application/json").content(rowsJson(101)))
                .andReturn().getResponse().getContentAsString();
        Object code101 = JsonPath.read(body101, "$.code");
        Object message101 = JsonPath.read(body101, "$.message");
        assertThat(String.valueOf(code101)).as("越界应回业务失败档，body=" + body101).isEqualTo("500");
        assertThat(String.valueOf(message101)).contains("单次更新的 SKU 数量过多，上限 100 条");

        // 写前拒：两发之后夹具四行的账面一个字节都没动
        assertThat(one("SELECT CONCAT(stock,'/',IFNULL(lock_stock,-1)) FROM pms_sku_stock WHERE id = " + SKU_IDLE))
                .isEqualTo("10/0");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT)).isEqualTo(4);
    }

    /** 造 n 条**不存在**的 id 行：数量门之外的值都合法 ⇒ 100 条那发会恰停在第 1 条的「SKU 不存在」上（可预测、零写入） */
    private static String rowsJson(int n) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append("{\"id\":").append(996_900L + i)
                    .append(",\"skuCode\":\"IT-B349-").append(i)
                    .append("\",\"price\":99.00,\"stock\":10,\"lowStock\":1,\"pic\":\"p\",\"sale\":0,\"spData\":\"{}\"}");
        }
        return sb.append("]").toString();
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
}
