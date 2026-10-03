package com.dev.mall.portal.it;

import com.dev.mall.portal.domain.MemberProductCollection;
import com.dev.mall.portal.domain.MemberReadHistory;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;

import java.util.Date;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批136（关批135 挂的那格 ⚪）：P-35 注销级联的 <b>Mongo 那两格</b> 与 <b>券名额回退的活路径</b> 进活体判据。
 *
 * <p>此前 {@code MemberCancelTest} 是 Mockito 桩：它断的是「服务调了 {@code deleteAllByMemberId}」，
 * ⛔ 断不到「Mongo 里那两批文档真没了」——直连 repository 的写法（服务注释里记着：绕开那两个 service 是为了不断循环依赖）
 * 一旦集合名/字段映射对不上，桩测照样绿。本类把三条真链路量齐：
 * <ol>
 *   <li><b>Mongo 两集合</b>：注销者的浏览记录与收藏<b>清零</b>，对照会员的一条不许少；</li>
 *   <li><b>MySQL 三张表 + 券名额</b>：车行/地址/券历史按人删干净，且回退是<b>每条历史各一次</b>
 *       （两条历史 ⇒ {@code count} 只 +1 就是循环写错，桩测里这条是 verify 次数、活库里才是真数）；</li>
 *   <li><b>{@code phone} 唯一索引</b>：第二个注销者也必须成功 —— 服务里那句「置 NULL 而不是置空串，
 *       因为 {@code idx_phone} 是唯一索引、多个空串会撞键」只有在真 MySQL 上才测得到（桩测永远不会撞）。</li>
 * </ol>
 *
 * <p>工装照 {@code ReadHistoryOwnershipIT}：Mongo 由本类自带（{@code mongo:4} = 本机已有镜像的标准短名，
 * 本机 Docker Hub 直连不通），MySQL/Redis/RabbitMQ 走共用单例；会员态只能由<b>真 HTTP</b> {@code /sso/login} 建立；
 * 反证类断言一律配<b>阳性对照</b>；夹具号段 997_6xx（会员）/ 970_6xx（券）避开邻居，{@code @AfterEach} 双端清干净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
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
class MemberCancelCascadeIT {

    private static final long MEMBER_A = 997_601L;
    private static final long MEMBER_B = 997_602L;
    private static final long COUPON_ID = 970_601L;
    private static final long PRODUCT_ID = 997_002L;

    /** 口令只活在本进程的夹具行里，不是任何环境的凭据 */
    private static final String MEMBER_PASSWORD = "it-mc-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final GenericContainer<?> MONGO = new GenericContainer<>("mongo:4").withExposedPorts(27017);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MongoTemplate mongoTemplate;

    /** 🔴 集合名现场取（与服务同源：都走 {@code getCollectionName(实体)}），⛔ 不写字符串常量当第二份知识 */
    private String historyCollection() {
        return mongoTemplate.getCollectionName(MemberReadHistory.class);
    }

    private String collectionCollection() {
        return mongoTemplate.getCollectionName(MemberProductCollection.class);
    }

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        MONGO.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
        registry.add("spring.data.mongodb.host", MONGO::getHost);
        registry.add("spring.data.mongodb.port", () -> String.valueOf(MONGO.getMappedPort(27017)));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                // phone 唯一索引 idx_phone 是真的（document/sql/mall.sql:2734）⇒ 两个夹具号必须不同
                memberSql(MEMBER_A, "it_mc_a", "IT 注销 A", "19900099761"),
                memberSql(MEMBER_B, "it_mc_b", "IT 注销 B", "19900099762"),
                // 窗口全开、count=5 剩余名额、receive_count=3（A 两条 + B 一条）
                "INSERT INTO sms_coupon (id, name, count, per_limit, publish_count, use_count, receive_count,"
                        + " enable_time, start_time, end_time, use_type, min_point, amount, code)"
                        + " VALUES (" + COUPON_ID + ", 'it-cancel-coupon', 5, NULL, 8, 0, 3,"
                        + " DATE_SUB(NOW(), INTERVAL 1 HOUR), DATE_SUB(NOW(), INTERVAL 1 HOUR),"
                        + " DATE_ADD(NOW(), INTERVAL 1 DAY), 0, 0, 1, 'ITC" + COUPON_ID + "')",
                couponHistorySql(COUPON_ID, MEMBER_A, "ITCA1"),
                couponHistorySql(COUPON_ID, MEMBER_A, "ITCA2"),
                couponHistorySql(COUPON_ID, MEMBER_B, "ITCB1"),
                cartSql(MEMBER_A, 2),
                cartSql(MEMBER_B, 1),
                addressSql(MEMBER_A, 2),
                addressSql(MEMBER_B, 1));
        insertHistory(MEMBER_A, 2);
        insertHistory(MEMBER_B, 1);
        insertCollection(MEMBER_A, 2);
        insertCollection(MEMBER_B, 1);
    }

    @AfterEach
    void removeFixtures() {
        mongoTemplate.remove(Query.query(Criteria.where("memberId").in(MEMBER_A, MEMBER_B)), historyCollection());
        mongoTemplate.remove(Query.query(Criteria.where("memberId").in(MEMBER_A, MEMBER_B)), collectionCollection());
        MallMysqlContainer.update(
                "DELETE FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID,
                "DELETE FROM sms_coupon WHERE id = " + COUPON_ID,
                "DELETE FROM oms_cart_item WHERE member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM ums_member_receive_address WHERE member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String memberSql(long id, String username, String nickname, String phone) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + id + ", '" + username + "', '"
                + cn.hutool.crypto.digest.BCrypt.hashpw(MEMBER_PASSWORD, cn.hutool.crypto.digest.BCrypt.gensalt())
                + "', '" + nickname + "', '" + phone + "', 1, NOW())";
    }

    private static String couponHistorySql(long couponId, long memberId, String code) {
        return "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                + " use_status, create_time) VALUES (" + couponId + ", " + memberId + ", '" + code
                + "', 'it-mc', 1, 0, NOW())";
    }

    /** 车行按「每个会员 N 条」铺：判据比的是条数，⛔ 不指定 id（AUTO_INCREMENT 由库给）。列名按 dump：`quantity`/`price`/`create_date` */
    private static String cartSql(long memberId, int rows) {
        StringBuilder sb = new StringBuilder("INSERT INTO oms_cart_item (product_id, quantity, member_id,"
                + " product_name, create_date) VALUES ");
        for (int i = 1; i <= rows; i++) {
            sb.append(i > 1 ? "," : "").append("(").append(PRODUCT_ID).append(", ").append(i).append(", ")
                    .append(memberId).append(", 'it-cancel-cart', NOW())");
        }
        return sb.toString();
    }

    /** 这张表没有 create_time 列（dump 到 detail_address 为止），⛔ 别照着别的表惯有的写法加 */
    private static String addressSql(long memberId, int rows) {
        StringBuilder sb = new StringBuilder("INSERT INTO ums_member_receive_address (member_id, name, phone_number,"
                + " default_status, post_code, province, city, region, detail_address) VALUES ");
        for (int i = 1; i <= rows; i++) {
            sb.append(i > 1 ? "," : "").append("(").append(memberId).append(", 'it-name', '1990009976")
                    .append(memberId == MEMBER_A ? 1 : 2).append("', ").append(i)
                    .append(", '000000', '省', '市', '区', 'it-detail')");
        }
        return sb.toString();
    }

    /** 🔴 原始 Document（与 {@code ReadHistoryOwnershipIT} 同因：服务那侧的映射按实体走，夹具要的是集合里真有） */
    private void insertHistory(long memberId, int rows) {
        for (int i = 1; i <= rows; i++) {
            mongoTemplate.insert(new Document("_id", new ObjectId())
                    .append("memberId", memberId)
                    .append("memberNickname", "it-mc")
                    .append("productId", PRODUCT_ID)
                    .append("productName", "IT-浏览记录-" + memberId + "-" + i)
                    .append("productPrice", "198.00")
                    .append("createTime", new Date()), historyCollection());
        }
    }

    private void insertCollection(long memberId, int rows) {
        for (int i = 1; i <= rows; i++) {
            mongoTemplate.insert(new Document("_id", new ObjectId())
                    .append("memberId", memberId)
                    .append("memberNickname", "it-mc")
                    .append("productId", PRODUCT_ID + i)
                    .append("productName", "IT-收藏-" + memberId + "-" + i)
                    .append("productPrice", "198.00")
                    .append("createTime", new Date()), collectionCollection());
        }
    }

    private long countDocs(String collection, long memberId) {
        return mongoTemplate.count(Query.query(Criteria.where("memberId").is(memberId)), collection);
    }

    private String tokenOf(String username) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", username).param("password", MEMBER_PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        if (!m.find()) {
            throw new AssertionError("登录没拿到 token，响应=" + body);
        }
        return m.group(1);
    }

    private int cancel(String username) throws Exception {
        return Integer.parseInt(jsonPathOf(mockMvc.perform(post("/sso/member/cancel")
                .header("Authorization", "Bearer " + tokenOf(username))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"" + MEMBER_PASSWORD + "\",\"confirm\":true}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "code"));
    }

    private static String jsonPathOf(String body, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\"[^\"]*\"|[^,}]+)").matcher(body);
        if (!m.find()) {
            throw new AssertionError("响应里没有 " + key + " 字段：" + body);
        }
        return m.group(1).replace("\"", "");
    }

    private long mysqlCount(String table, long memberId) {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM " + table + " WHERE member_id = " + memberId);
    }

    @Test
    @DisplayName("批135 那格 ⚪ 转真：注销把 Mongo 两集合按人清零，对照会员一条不许少")
    void cancelWipesBothMongoCollectionsForTheCancelledMemberOnly() throws Exception {
        // 前置：夹具真铺上了（否则"清零"可以靠"压根没铺"绿）
        assertThat(countDocs(historyCollection(), MEMBER_A)).as("A 的浏览记录起手 2 条").isEqualTo(2);
        assertThat(countDocs(collectionCollection(), MEMBER_A)).as("A 的收藏起手 2 条").isEqualTo(2);
        assertThat(countDocs(historyCollection(), MEMBER_B)).as("B 的浏览记录起手 1 条").isEqualTo(1);
        assertThat(countDocs(collectionCollection(), MEMBER_B)).as("B 的收藏起手 1 条").isEqualTo(1);

        assertThat(cancel("it_mc_a")).as("注销回执 code").isEqualTo(200);

        assertThat(countDocs(historyCollection(), MEMBER_A)).as("注销后 A 的浏览记录必须归 0").isZero();
        assertThat(countDocs(collectionCollection(), MEMBER_A)).as("注销后 A 的收藏必须归 0").isZero();
        // 🔴 阳性对照：同一次调用里 B 的一条都不能少（memberId 条件写丢就会红在这里）
        assertThat(countDocs(historyCollection(), MEMBER_B)).as("B 的浏览记录必须原样").isEqualTo(1);
        assertThat(countDocs(collectionCollection(), MEMBER_B)).as("B 的收藏必须原样").isEqualTo(1);
    }

    @Test
    @DisplayName("注销把 MySQL 三张表按人删干净，且券名额是「每条历史各回退一次」")
    void cancelWipesMySqlRowsAndRollsBackOneQuotaPerHistoryRow() throws Exception {
        assertThat(mysqlCount("oms_cart_item", MEMBER_A)).as("A 的车行起手 2 条").isEqualTo(2);
        assertThat(mysqlCount("ums_member_receive_address", MEMBER_A)).as("A 的地址起手 2 条").isEqualTo(2);
        assertThat(mysqlCount("sms_coupon_history", MEMBER_A)).as("A 的券历史起手 2 条").isEqualTo(2);

        assertThat(cancel("it_mc_a")).isEqualTo(200);

        assertThat(mysqlCount("oms_cart_item", MEMBER_A)).as("A 的车行要归 0").isZero();
        assertThat(mysqlCount("ums_member_receive_address", MEMBER_A)).as("A 的地址要归 0").isZero();
        assertThat(mysqlCount("sms_coupon_history", MEMBER_A)).as("A 的券历史要归 0").isZero();
        // 🔴 阳性对照：B 的三张表各 1 条，一条不许被连坐
        assertThat(mysqlCount("oms_cart_item", MEMBER_B)).as("B 的车行不许动").isEqualTo(1);
        assertThat(mysqlCount("ums_member_receive_address", MEMBER_B)).as("B 的地址不许动").isEqualTo(1);
        assertThat(mysqlCount("sms_coupon_history", MEMBER_B)).as("B 的券历史不许动").isEqualTo(1);

        // A 有 2 条历史 ⇒ count 5→7、receive_count 3→1。只 +1 就是循环写成"整次注销回退一次"
        assertThat(MallMysqlContainer.scalarLong("SELECT count FROM sms_coupon WHERE id = " + COUPON_ID))
                .as("两条历史 ⇒ 剩余名额要 +2（不是 +1）").isEqualTo(7);
        assertThat(MallMysqlContainer.scalarLong("SELECT receive_count FROM sms_coupon WHERE id = " + COUPON_ID))
                .as("两条历史 ⇒ 已领数要 -2").isEqualTo(1);
    }

    @Test
    @DisplayName("第二个注销者不许撞 idx_phone：phone 置 NULL 而不是空串，这条只有真 MySQL 测得到")
    void secondCancelledMemberDoesNotCollideOnTheUniquePhoneIndex() throws Exception {
        assertThat(MallMysqlContainer.scalarString("SELECT phone FROM ums_member WHERE id = " + MEMBER_A))
                .as("前置：A 起手有手机号").isEqualTo("19900099761");

        assertThat(cancel("it_mc_a")).as("第一个注销").isEqualTo(200);
        assertThat(cancel("it_mc_b")).as("🔴 第二个注销也必须成：置空串会在唯一索引 idx_phone 上撞键").isEqualTo(200);

        for (long id : new long[]{MEMBER_A, MEMBER_B}) {
            assertThat(MallMysqlContainer.scalarString("SELECT phone FROM ums_member WHERE id = " + id))
                    .as("会员 " + id + " 的 phone 要是 NULL（不是空串）").isNull();
            assertThat(MallMysqlContainer.scalarString("SELECT username FROM ums_member WHERE id = " + id))
                    .as("会员 " + id + " 的 username 要匿名化").isEqualTo("deleted_" + id);
            assertThat(MallMysqlContainer.scalarLong("SELECT status FROM ums_member WHERE id = " + id))
                    .as("会员 " + id + " 要停用").isZero();
        }
    }
}
