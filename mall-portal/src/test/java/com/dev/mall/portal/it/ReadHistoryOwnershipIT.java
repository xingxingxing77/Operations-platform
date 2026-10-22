package com.dev.mall.portal.it;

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
 * 浏览记录删除接口 {@code POST /member/readHistory/delete} 的归属校验：会员只能删除自己的浏览记录。
 *
 * <p>被固化的行为：A 传 B 的记录 id ⇒ {@code code:500} 且 B 的文档仍在；
 * 混合传"自己 1 条 + 他人 1 条"⇒ {@code data:1}，只删掉自己那条。守卫本体是
 * {@code MemberReadHistoryServiceImpl.delete} 里的 {@code Criteria.where("_id").in(...).and("memberId").is(...)}——
 * 若只按 {@code _id} 删，任何会员拿到别人的记录 id 就能删他人的浏览记录。
 *
 * <p>为什么单开一个类、自带一套中间件：这是本链路唯一依赖 <b>Mongo</b> 的用例，现有
 * {@link PortalItMiddleware} 只提供 MySQL/Redis/RabbitMQ，Mongo 由本类自己起
 * （{@code GenericContainer("mongo:4")}，用本地已有镜像的标准短名——本机 Docker Hub 直连不通）。
 *
 * <p>夹具纪律与 {@code OwnershipGuardIT} 相同：会员登录态只能由真实 HTTP {@code /sso/login} 建立，
 * 拒绝类断言必须配正向对照（本人删自己的仍要 {@code code:200 / data:1}，否则"删不动"可能只是链路坏了）；
 * 夹具数据落在 997_4xx 号段并在 {@code @AfterEach} 清干净（Mongo 按 memberId、MySQL 按 id）；
 * {@code @RequestParam("ids")} 是查询参数（可重复键），不是请求体。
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
class ReadHistoryOwnershipIT {

    private static final long MEMBER_A = 997_401L;
    private static final long MEMBER_B = 997_402L;

    /** 口令只活在本进程的夹具行里，不是任何环境的凭据 */
    private static final String MEMBER_PASSWORD = "it-rh-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    /** mongo:4 用的是本机已有镜像的标准短名（本机 Docker Hub 直连不通，不走远端拉取） */
    private static final GenericContainer<?> MONGO = new GenericContainer<>("mongo:4").withExposedPorts(27017);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MongoTemplate mongoTemplate;

    /** 集合名现场从实体取（与 {@code MemberReadHistoryServiceImpl} 同源，都走 getCollectionName）——
     *  另写一个字符串常量就成了第二份知识，实体一改名两边就错开。 */
    private String collection() {
        return mongoTemplate.getCollectionName(MemberReadHistory.class);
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

    private String docA;
    private String docB;

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                memberSql(MEMBER_A, "it_rh_a", "IT read-history A", "19900099741"),
                memberSql(MEMBER_B, "it_rh_b", "IT read-history B", "19900099742"));
        docA = insertDoc(MEMBER_A, "IT-浏览记录-A");
        docB = insertDoc(MEMBER_B, "IT-浏览记录-B");
    }

    @AfterEach
    void removeFixtures() {
        mongoTemplate.remove(Query.query(Criteria.where("memberId").in(MEMBER_A, MEMBER_B)), collection());
        MallMysqlContainer.update(("DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")"));
    }

    private static String memberSql(long id, String username, String nickname, String phone) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + id + ", '" + username + "', '"
                + cn.hutool.crypto.digest.BCrypt.hashpw(MEMBER_PASSWORD, cn.hutool.crypto.digest.BCrypt.gensalt())
                + "', '" + nickname + "', '" + phone + "', 1, NOW())";
    }

    /** 用原始 Document 插入，让 {@code _id} 真的是 ObjectId：删除守卫的 Criteria 也按 ObjectId 比较，
     *  走实体插入会因 {@code @Id} 是 String 而两边形态不一致。 */
    private String insertDoc(long memberId, String productName) {
        ObjectId oid = new ObjectId();
        mongoTemplate.insert(new Document("_id", oid)
                .append("memberId", memberId)
                .append("memberNickname", "it-rh")
                .append("productId", 997_002L)
                .append("productName", productName)
                .append("productPrice", "198.00")
                .append("createTime", new Date()), collection());
        return oid.toHexString();
    }

    private boolean docExists(String hexId) {
        return mongoTemplate.exists(Query.query(Criteria.where("_id").is(new ObjectId(hexId))), collection());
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

    @Test
    @DisplayName("§6 最后一条·反证：A 只传 B 的记录 id ⇒ code:500，且 B 的文档与 A 自己的文档都还在")
    void foreignIdsAreRejectedAndNothingIsDeleted() throws Exception {
        String tokenA = tokenOf("it_rh_a");

        mockMvc.perform(post("/member/readHistory/delete")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", docB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500));

        assertThat(docExists(docB)).as("B 的浏览记录必须还在（否则任何会员拿到别人的 id 就能删他人记录）").isTrue();
        assertThat(docExists(docA)).as("这一发连 A 自己的也不该动").isTrue();
    }

    @Test
    @DisplayName("§6 最后一条·正向对照：A 传自己的记录 id ⇒ code:200 / data:1，自己的文档真被删")
    void ownerCanStillDeleteOwnRecord() throws Exception {
        String tokenA = tokenOf("it_rh_a");

        mockMvc.perform(post("/member/readHistory/delete")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", docA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(1));

        assertThat(docExists(docA)).as("本人删自己的必须真删（否则上面的 500 可能只是链路坏了）").isFalse();
        assertThat(docExists(docB)).as("B 的不许受影响").isTrue();
    }

    @Test
    @DisplayName("§6 最后一条·混合：A 传「自己 1 条 + 他人 1 条」⇒ data:1，只删掉自己那条")
    void mixedDeleteRemovesOnlyTheOwnHalf() throws Exception {
        String tokenA = tokenOf("it_rh_a");

        mockMvc.perform(post("/member/readHistory/delete")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", docA, docB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(1));

        assertThat(docExists(docA)).as("自己的那条要被删").isFalse();
        assertThat(docExists(docB)).as("他人的那条必须原样留着").isTrue();
    }
}