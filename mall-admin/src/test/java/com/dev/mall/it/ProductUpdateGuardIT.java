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
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 后台商品编辑守卫的集成测试：真 HTTP 打 {@code POST /product/update/{id}}。
 * 历史上出过的数据损坏就是接口调用打出来的（一次编辑回 200、但未提交的子表数据被清空）。
 *
 * <p>三类必须同时成立的语义（前两类互为反证）：
 * <ol>
 *   <li>{@code null}（payload 没带这一类）⇒ 整类<b>不碰</b>。</li>
 *   <li>{@code []}（带了、但是空的）⇒ 整类<b>清空</b>；这是后台「删规格/删属性」的既有能力，
 *       守卫不许把它一起关掉 —— 前端就是这么表达的
 *       （{@code mall-admin-web} 的 {@code src/views/pms/product/components/ProductAttrDetail.vue}
 *       删规格/删属性是逐行调 {@code DELETE /sku/delete/{pid}/{skuId}} 删到底 ⇒ 提交空数组；
 *       提交前属性值列表也会被置空后 merge 进 payload）。</li>
 *   <li>中途失败 ⇒ <b>全部回滚</b>。事务来自接口 {@code PmsProductService.update()} 与实现类上的
 *       {@code @Transactional}（接口上的注解早已存在）；实测只摘实现类那份时本类仍全绿、两处同时摘掉才会红，
 *       所以实现类上那一份是把既有事务显式钉到被代理的类上，不是新增能力。</li>
 * </ol>
 *
 * <p>同一守卫共覆盖七类子表：SKU / 阶梯 / 满减 / 属性值 / 会员价，加上专题关联
 * （{@code cms_subject_product_relation}）与优选专区关联（{@code cms_prefrence_area_product_relation}）。
 * 后两类同样要有夹具行与两向断言（没提交 ⇒ 一行不动；提交 {@code []} ⇒ 清空），
 * 否则夹具里没有它们的行时，摘掉那两处守卫本类照样全绿。
 *
 * <p>另测一条只读对账接口 {@code GET /internal/stock/anomalies}：它必须<b>读得出来也改不掉</b>
 * （本系统不给后台直接改 {@code lock_stock} 的能力，异常账面留给人工处置），
 * 且挂在 {@code /internal/**} 下由内部凭据守卫 —— 没带凭据不能拿到 2xx。
 *
 * <p>夹具一律自建在 99.7 万段，不碰种子商品 27（种子库的 sku 98/102 上有 {@code -24}/{@code -8} 两条历史脏值，
 * 由只读对账接口暴露给人工处置，不得清洗改动）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-reconcile-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 登录 seam：本类请求默认带已登录 token（业务断言不受鉴权改动影响）
class ProductUpdateGuardIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long PRODUCT_ID = 997_001L;
    private static final long SKU_A = 997_101L;
    private static final long SKU_B = 997_102L;
    private static final long SKU_C = 997_103L;
    private static final long SKU_NEG_LOCK = 997_105L;
    private static final long SKU_NEG_SELLABLE = 997_106L;
    // 双向对账的夹具行：lock_stock>0 而名下无在途单 ⇒ Σ在途=0 ⇒ 必须报 lock_drift
    private static final long SKU_DRIFT = 997_107L;
    private static final long LADDER_1 = 997_201L;
    private static final long LADDER_2 = 997_202L;
    private static final long FULL_REDUCTION_1 = 997_211L;
    private static final long ATTR_VALUE_1 = 997_221L;
    private static final long ATTR_VALUE_2 = 997_222L;
    private static final long MEMBER_PRICE_1 = 997_231L;
    // 七类子表里最后两类（专题 / 优选专区关联）：守卫代码早就在，但夹具里没有它们的行、也没有断言覆盖
    // ⇒ 摘掉那两处守卫测试照样全绿；补上夹具行才能把守卫真正钉住
    private static final long SUBJECT_REL_1 = 997_241L;
    private static final long PREF_AREA_REL_1 = 997_251L;
    private static final String ALL_SKU_IDS = SKU_A + "," + SKU_B + "," + SKU_C + "," + SKU_NEG_LOCK
            + "," + SKU_NEG_SELLABLE + "," + SKU_DRIFT;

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
                        + " VALUES (" + PRODUCT_ID + ", 'IT-T42-probe', 'IT-SN-997001', 99.00, 300, 0, 1, 'it fixture')",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES"
                        // SKU_A 的 lock_stock 必须是 0：对账口会报「lock_stock ≠ Σ在途」，
                        // 而本夹具没有任何在途单（Σ在途=0）⇒ 非 0 会让这条「干净行」被报成 lock_drift。
                        // 置 0 让它真干净；drift 那一档由下面新增的 SKU_DRIFT 承担。
                        + " (" + SKU_A + ", " + PRODUCT_ID + ", 'IT-SKU-997101', 99.00, 10, 0),"
                        + " (" + SKU_B + ", " + PRODUCT_ID + ", 'IT-SKU-997102', 99.00, 20, 0),"
                        + " (" + SKU_C + ", " + PRODUCT_ID + ", 'IT-SKU-997103', 99.00, 30, 0),"
                        // 两条刻意造坏的账面行，给只读对账接口用（形状照种子库 sku 98 的 -24 与「锁得比库存多」那种）
                        + " (" + SKU_NEG_LOCK + ", " + PRODUCT_ID + ", 'IT-SKU-NEGLOCK', 99.00, 10, -5),"
                        + " (" + SKU_NEG_SELLABLE + ", " + PRODUCT_ID + ", 'IT-SKU-NEGSELL', 99.00, 1, 10),"
                        // lock_stock=3 而名下无在途单 ⇒ Σ在途=0 ⇒ 双向对账的「另一侧」（lock_drift）必须报出来
                        + " (" + SKU_DRIFT + ", " + PRODUCT_ID + ", 'IT-SKU-DRIFT', 99.00, 10, 3)",
                "INSERT INTO pms_product_ladder (id, product_id, `count`, discount, price) VALUES"
                        + " (" + LADDER_1 + ", " + PRODUCT_ID + ", 2, 0.80, 79.20),"
                        + " (" + LADDER_2 + ", " + PRODUCT_ID + ", 5, 0.70, 69.30)",
                "INSERT INTO pms_product_full_reduction (id, product_id, full_price, reduce_price) VALUES"
                        + " (" + FULL_REDUCTION_1 + ", " + PRODUCT_ID + ", 100.00, 10.00)",
                "INSERT INTO pms_product_attribute_value (id, product_id, product_attribute_id, value) VALUES"
                        + " (" + ATTR_VALUE_1 + ", " + PRODUCT_ID + ", 1, '颜色:IT红'),"
                        + " (" + ATTR_VALUE_2 + ", " + PRODUCT_ID + ", 2, '尺码:IT XL')",
                "INSERT INTO pms_member_price (id, product_id, member_level_id, member_price, member_level_name) VALUES"
                        + " (" + MEMBER_PRICE_1 + ", " + PRODUCT_ID + ", 1, 88.00, 'IT会员')",
                // 两类 cms 关联（专题 / 优选专区）—— 列形状照 mall.sql（两表都是 id 主键 + 业务外键）
                "INSERT INTO cms_subject_product_relation (id, subject_id, product_id) VALUES"
                        + " (" + SUBJECT_REL_1 + ", 1, " + PRODUCT_ID + ")",
                "INSERT INTO cms_prefrence_area_product_relation (id, prefrence_area_id, product_id) VALUES"
                        + " (" + PREF_AREA_REL_1 + ", 1, " + PRODUCT_ID + ")");
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT_ID))
                .as("前置：夹具 SKU 必须是 6 行（MO-M11-6a 加了一行 lock_drift）").isEqualTo(6);
        assertThat(count("SELECT COUNT(*) FROM pms_product_ladder WHERE product_id = " + PRODUCT_ID))
                .as("前置：阶梯 2 行").isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM cms_subject_product_relation WHERE product_id = " + PRODUCT_ID))
                .as("前置：专题关联 1 行（没有它，下面那条'不许清零'断的就只是 0==0）").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cms_prefrence_area_product_relation WHERE product_id = " + PRODUCT_ID))
                .as("前置：优选专区关联 1 行").isEqualTo(1);
    }

    @AfterEach
    void removeFixtures() {
        update(
                "DELETE FROM pms_sku_stock WHERE id IN (" + ALL_SKU_IDS + ")",
                "DELETE FROM pms_product_ladder WHERE id IN (" + LADDER_1 + "," + LADDER_2 + ")",
                "DELETE FROM pms_product_full_reduction WHERE id = " + FULL_REDUCTION_1,
                "DELETE FROM pms_product_attribute_value WHERE id IN (" + ATTR_VALUE_1 + "," + ATTR_VALUE_2 + ")",
                "DELETE FROM pms_member_price WHERE id = " + MEMBER_PRICE_1,
                "DELETE FROM cms_subject_product_relation WHERE id = " + SUBJECT_REL_1,
                "DELETE FROM cms_prefrence_area_product_relation WHERE id = " + PREF_AREA_REL_1,
                "DELETE FROM pms_product WHERE id = " + PRODUCT_ID);
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT_ID))
                .as("本类不得留下 SKU 残留").isZero();
        assertThat(count("SELECT COUNT(*) FROM cms_subject_product_relation WHERE id = " + SUBJECT_REL_1))
                .as("本类不得在 cms_subject_product_relation 留下残留").isZero();
        assertThat(count("SELECT COUNT(*) FROM cms_prefrence_area_product_relation WHERE id = " + PREF_AREA_REL_1))
                .as("本类不得在 cms_prefrence_area_product_relation 留下残留").isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_product WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留商品残留").isZero();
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

    /** 真走一遍接口：HTTP 状态 + body 的 code 都要（本项目的失败体是 HTTP 200 + code:500） */
    private String postUpdate(String jsonBody) throws Exception {
        return mockMvc.perform(post("/product/update/" + PRODUCT_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    @DisplayName("T-42①：payload 没带子表键 ⇒ 那一类一行都不动（改前是整类清空且仍回 200）")
    void partialPayloadLeavesUnsubmittedClassesUntouched() throws Exception {
        String body = postUpdate("{\"name\":\"IT-T42-renamed\",\"stock\":250,"
                + "\"skuStockList\":[{\"id\":" + SKU_A + ",\"skuCode\":\"IT-SKU-997101\",\"price\":98.00,\"stock\":12}]}");
        assertThat(JsonPath.<Integer>read(body, "$.code")).as("接口必须回 200 档").isEqualTo(200);

        assertThat(one("SELECT name FROM pms_product WHERE id = " + PRODUCT_ID))
                .as("阳性对照：提交了的商品头字段真被改了").isEqualTo("IT-T42-renamed");
        assertThat(one("SELECT CONCAT(stock,'/',price) FROM pms_sku_stock WHERE id = " + SKU_A))
                .as("阳性对照：提交的那条 SKU 真被更新").isEqualTo("12/98.00");
        // 反向断言：没提交的那些类必须原样在
        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT_ID))
                .as("🔴 只提交 1 条 SKU 不得删掉另外 5 条（改前只剩 1 条；MO-M11-6a 起夹具共 6 行）").isEqualTo(6);
        assertThat(count("SELECT COUNT(*) FROM pms_product_ladder WHERE product_id = " + PRODUCT_ID))
                .as("🔴 没提交阶梯 ⇒ 2 行不许清零").isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM pms_product_full_reduction WHERE product_id = " + PRODUCT_ID))
                .as("🔴 没提交满减 ⇒ 1 行不许清零").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM pms_product_attribute_value WHERE product_id = " + PRODUCT_ID))
                .as("🔴 没提交属性值 ⇒ 2 行不许清零").isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM pms_member_price WHERE product_id = " + PRODUCT_ID))
                .as("🔴 没提交会员价 ⇒ 1 行不许清零").isEqualTo(1);
        // 这两类（专题 / 优选专区关联）的守卫本来就在 replaceOnlyWhenSubmitted 路径上，
        // 但此前夹具没有它们的行 ⇒ 把这两处守卫摘掉这些断言也不会红；补上夹具行后守卫才真正被覆盖
        assertThat(count("SELECT COUNT(*) FROM cms_subject_product_relation WHERE product_id = " + PRODUCT_ID))
                .as("🔴 没提交专题关联 ⇒ 1 行不许清零（批298 补：此前无夹具无条件）").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cms_prefrence_area_product_relation WHERE product_id = " + PRODUCT_ID))
                .as("🔴 没提交优选专区关联 ⇒ 1 行不许清零（批298 补：此前无夹具无条件）").isEqualTo(1);
        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_NEG_LOCK))
                .as("未提交的 SKU 连账面数字都不该被顺手改写").isEqualTo("10/-5");
    }

    @Test
    @DisplayName("T-42②：提交了但是空数组 ⇒ 照旧清空这一类（后台删规格/删属性的能力不能被收口顺手关掉）")
    void submittedEmptyListStillClearsThatClass() throws Exception {
        // 带一个商品头字段是有意的：updateByPrimaryKeySelective 全靠 selective 拼 SET，
        // 整份 payload 一个非空字段都没有的话 SQL 会是 `UPDATE pms_product WHERE id=?`（语法错），
        // 那会让这条断言红在夹具而不是红在语义上
        String body = postUpdate("{\"stock\":200,\"skuStockList\":[],\"productLadderList\":[],"
                + "\"productAttributeValueList\":[],\"subjectProductRelationList\":[]}");
        assertThat(JsonPath.<Integer>read(body, "$.code")).isEqualTo(200);

        assertThat(count("SELECT COUNT(*) FROM pms_sku_stock WHERE product_id = " + PRODUCT_ID))
                .as("空数组 = 明确要求清空 SKU").isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_product_ladder WHERE product_id = " + PRODUCT_ID))
                .as("空数组 = 明确要求清空阶梯").isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_product_attribute_value WHERE product_id = " + PRODUCT_ID))
                .as("空数组 = 明确要求清空属性值").isZero();
        assertThat(count("SELECT COUNT(*) FROM cms_subject_product_relation WHERE product_id = " + PRODUCT_ID))
                .as("批298：空数组同样要能清空专题关联（守卫收窄了'没提交'那一档，⛔ 没顺手关掉清空能力）").isZero();
        assertThat(count("SELECT COUNT(*) FROM pms_product_full_reduction WHERE product_id = " + PRODUCT_ID))
                .as("🔴 反向对照：这次<b>没带</b>满减这个键，它必须还在（与上面三档同一次调用里分开）").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM pms_member_price WHERE product_id = " + PRODUCT_ID))
                .as("同理：没带会员价 ⇒ 还在").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cms_prefrence_area_product_relation WHERE product_id = " + PRODUCT_ID))
                .as("同理：没带优选专区关联 ⇒ 还在（清空的那类与留下的那类在同一次调用里分开）").isEqualTo(1);
    }

    /**
     * 中途失败必须整体回滚。
     *
     * <p>这条测试刻意先做一次会成功的改写，证明写入真的落库，再打一发中途失败的请求，
     * 断它把上一次真落库的值退了回来。只断"值没变"是不够的："库里没动"既可能是回滚成功，
     * 也可能是这条链路压根没把写落进库，两者读出来一模一样。
     *
     * <p>顺带验证的既有行为：这类异常不会被转成 {@code 200 + code:500} 的业务体，而是真抛到容器 ——
     * {@code GlobalExceptionHandler} 只登记 ApiException 与外部依赖那一族，刻意不加 catch-all。
     * 所以断的是"请求真失败"（抛 ServletException），不是响应体。
     */
    @Test
    @DisplayName("批15 拍板 #4：先证写入真落库，再证中途失败 ⇒ 已写的商品头与 SKU 一起回滚")
    void midwayFailureRollsBackEverythingTheUpdateAlreadyWrote() throws Exception {
        postUpdate("{\"name\":\"IT-T42-committed\",\"stock\":250,"
                + "\"skuStockList\":[{\"id\":" + SKU_A + ",\"skuCode\":\"IT-SKU-997101\",\"price\":77.00,\"stock\":15}]}");
        assertThat(one("SELECT name FROM pms_product WHERE id = " + PRODUCT_ID))
                .as("阳性对照：这条链路真的会写库（缺了它，下面的「回滚」可能只是「没写进去」）")
                .isEqualTo("IT-T42-committed");
        assertThat(one("SELECT CONCAT(stock,'/',price) FROM pms_sku_stock WHERE id = " + SKU_A))
                .as("阳性对照：SKU 的改写也真落库").isEqualTo("15/77.00");

        String tooLong = "I".repeat(300);
        assertThatThrownBy(() -> mockMvc.perform(post("/product/update/" + PRODUCT_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-T42-should-not-stick\",\"stock\":300,"
                                + "\"skuStockList\":[{\"id\":" + SKU_A + ",\"skuCode\":\"IT-SKU-997101\",\"price\":66.00,\"stock\":25}],"
                                + "\"productAttributeValueList\":[{\"id\":" + ATTR_VALUE_1 + ",\"productAttributeId\":1,\"value\":\"" + tooLong + "\"}]}")))
                .as("写序列中途报错 ⇒ 请求失败（本仓刻意不加 catch-all，D37 代价段③）")
                .isInstanceOf(jakarta.servlet.ServletException.class);

        assertThat(one("SELECT name FROM pms_product WHERE id = " + PRODUCT_ID))
                .as("🔴 失败那一次的商品头必须退回上一次真落库的值").isEqualTo("IT-T42-committed");
        assertThat(one("SELECT CONCAT(stock,'/',price) FROM pms_sku_stock WHERE id = " + SKU_A))
                .as("🔴 先执行的 SKU 更新也要一起退回").isEqualTo("15/77.00");
        assertThat(count("SELECT COUNT(*) FROM pms_product_attribute_value WHERE product_id = " + PRODUCT_ID))
                .as("被清空再插失败的那两类属性值要随事务回来").isEqualTo(2);
    }

    @Test
    @DisplayName("只读对账：无内部凭据拿不到 2xx；带上则两条坏账都报出来、且报完一行都没被顺手改")
    void reconcileEndpointIsGuardedAndReadOnly() throws Exception {
        // 没带凭据：admin 侧第一个内部接口，必须被 mall-common 的 /internal/** 守卫挡下
        mockMvc.perform(get("/internal/stock/anomalies"))
                .andExpect(status().isUnauthorized());

        String body = mockMvc.perform(get("/internal/stock/anomalies").param("limit", "50")
                        .header(InternalAuthInterceptor.HEADER, "it-reconcile-placeholder-not-a-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();

        List<Integer> negLockSkuIds = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_NEG_LOCK + ")].skuId");
        List<Integer> negSellSkuIds = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_NEG_SELLABLE + ")].skuId");
        List<String> negLockAnomaly = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_NEG_LOCK + ")].anomaly");
        List<String> negSellAnomaly = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_NEG_SELLABLE + ")].anomaly");
        assertThat(negLockSkuIds).as("lock_stock<0 的那行必须被报出来").hasSize(1);
        assertThat(negSellSkuIds).as("可售量<0 的那行必须被报出来").hasSize(1);
        assertThat(negLockAnomaly.get(0)).isEqualTo("negative_lock");
        assertThat(negSellAnomaly.get(0)).as("🔴 MO-M11-6a：可售为负的行**不**叠加 lock_drift（口径边界，逐字不变）")
                .isEqualTo("negative_sellable");

        // 双向对账的另一侧：lock_stock>0 而 Σ在途=0 ⇒ 必须报 lock_drift（且 Σ在途 读数一并回）
        List<Integer> driftSkuIds = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_DRIFT + ")].skuId");
        List<String> driftAnomaly = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_DRIFT + ")].anomaly");
        List<Integer> driftLock = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_DRIFT + ")].lockStock");
        List<Integer> driftInflight = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_DRIFT + ")].inflight");
        assertThat(driftSkuIds).as("lock_stock 与 Σ在途 不等的行必须被报出来").hasSize(1);
        assertThat(driftAnomaly.get(0)).isEqualTo("lock_drift");
        assertThat(driftLock.get(0)).as("该行 lock_stock = 3").isEqualTo(3);
        assertThat(driftInflight.get(0)).as("Σ在途 读数一并回（=0）").isZero();

        List<Integer> cleanSkuIds = JsonPath.read(body, "$.data[?(@.skuId == " + SKU_A + ")].skuId");
        assertThat(cleanSkuIds).as("🔴 反面：账面正常的行不许混进来（否则这接口只是把全表抄一遍）").isEmpty();

        assertThat(one("SELECT CONCAT(stock,'/',lock_stock) FROM pms_sku_stock WHERE id = " + SKU_NEG_LOCK))
                .as("🔴 只读：报完之后坏账还在原样（本仓不给后台改 lock_stock 的能力，清洗归手工 SQL + 用户处置）")
                .isEqualTo("10/-5");
    }
}
