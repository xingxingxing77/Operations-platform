package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.portal.service.UmsMemberCacheService;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批30 P0 五条读取口的<b>一手读数</b>（契约 {@code mall-agent-web/plan/pc/PC-01} N-1~N-4 + 母仓卡·批30 判据 ①②⑦）。
 * 真 MySQL（{@link MallMysqlContainer}）+ 真 Redis。
 *
 * <p>🔴 三条设计口径：
 * ① 每条新口都要有一次"请求真发对了"的阳性读数（不是只断它没红）；
 * ② 鉴权阴性对照按本仓实际形状断 —— portal 没有拦截器，匿名打要登录段拿到的是 <b>HTTP 200 + body code:401</b>；
 * ③ N-2 无评价必须回 {@code data=null} 而不是 0（{@code avgStar=0} 会被前端渲染成"0 分差评"）。
 *
 * <p>⚪ 等级种子是仓里现成的 4 档（{@code document/sql/mall.sql:2775-2778}：普通 1 / 黄金 1000 / 白金 5000 / 钻石 15000），
 * 本类<b>只读</b>它、不改它，会员行是自己的 9977xx 段。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b30-placeholder-not-a-secret",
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
class PortalReadEndpointsIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b30-" + UUID.randomUUID();
    private static final long MEMBER_A = 997_701L;
    private static final long MEMBER_B = 997_702L;
    private static final String PASSWORD = "it-b30-" + Long.toHexString(System.nanoTime());
    /** 自己的探针商品 id：评价聚合用它，绝不碰种子商品（免得把演示数据算进读数） */
    private static final long PRODUCT = 997_701L;
    private static final long CMT_A = 997_711L;
    private static final long CMT_B = 997_712L;
    private static final long CMT_HIDDEN = 997_713L;
    private static final long ORDER_A1 = 997_721L;
    private static final long ORDER_A2 = 997_722L;
    private static final long ORDER_A_DEL = 997_723L;
    private static final long ORDER_B1 = 997_724L;
    private static final long APPLY_A = 997_731L;
    private static final long APPLY_B = 997_732L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UmsMemberCacheService cacheService;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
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
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                // A：普通会员(4)、成长值 1200 ⇒ 下一档应当是白金(5000)
                memberSql(MEMBER_A, "it_pc_a", 4L, 1200, "199000997761"),
                memberSql(MEMBER_B, "it_pc_b", 1L, 300, "199000997762"),
                commentSql(CMT_A, 5, 1, "member/1/20260926/aaaa.png"),
                commentSql(CMT_B, 2, 1, null),
                commentSql(CMT_HIDDEN, 5, 0, "member/1/20260926/bbbb.png"),   // 已屏蔽：不许进聚合
                orderSql(ORDER_A1, MEMBER_A, "it_pc_a", 0, 0),
                orderSql(ORDER_A2, MEMBER_A, "it_pc_a", 3, 0),
                orderSql(ORDER_A_DEL, MEMBER_A, "it_pc_a", 1, 1),             // 已删除：不许计数
                orderSql(ORDER_B1, MEMBER_B, "it_pc_b", 2, 0),
                applySql(APPLY_A, MEMBER_A, "it_pc_a", 1),
                applySql(APPLY_B, MEMBER_B, "it_pc_b", 0));
        cacheService.delMember(MEMBER_A);
        cacheService.delMember(MEMBER_B);
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM pms_comment WHERE id IN (" + CMT_A + "," + CMT_B + "," + CMT_HIDDEN + ")",
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_A1 + "," + ORDER_A2 + ","
                        + ORDER_A_DEL + "," + ORDER_B1 + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_A1 + "," + ORDER_A2 + "," + ORDER_A_DEL + "," + ORDER_B1 + ")",
                "DELETE FROM oms_order_return_apply WHERE id IN (" + APPLY_A + "," + APPLY_B + ")",
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String memberSql(long id, String username, long levelId, int growth, String phone) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, create_time)"
                + " VALUES (" + id + ", '" + username + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + username + "', '" + phone + "', 1, "
                + levelId + ", " + growth + ", NOW())";
    }

    private static String commentSql(long id, int star, int showStatus, String pics) {
        return "INSERT INTO pms_comment (id, product_id, member_nick_name, product_name, star, create_time,"
                + " show_status, collect_couont, read_count, replay_count, content" + (pics == null ? "" : ", pics") + ")"
                + " VALUES (" + id + ", " + PRODUCT + ", 'it_pc_a', 'IT probe product', " + star + ", NOW(), "
                + showStatus + ", 0, 0, 0, 'it content'" + (pics == null ? "" : ", '" + pics + "'") + ")";
    }

    private static String orderSql(long id, long memberId, String username, int status, int deleteStatus) {
        return "INSERT INTO oms_order (id, member_id, member_username, order_sn, create_time, status, pay_type,"
                + " order_type, source_type, total_amount, pay_amount, confirm_status, delete_status,"
                + " receiver_name, receiver_phone) VALUES (" + id + ", " + memberId + ", '" + username
                + "', 'IT-B30-" + id + "', NOW(), " + status + ", 0, 0, 1, 198.00, 198.00, 0, " + deleteStatus
                + ", 'IT name', '19900000000')";
    }

    private static String applySql(long id, long memberId, String username, int status) {
        return "INSERT INTO oms_order_return_apply (id, order_id, product_id, order_sn, create_time, member_username,"
                + " product_name, product_count, product_price, product_real_price, return_amount, return_name,"
                + " return_phone, reason, description, proof_pics, status, handle_time)"
                + " VALUES (" + id + ", " + (id - 10) + ", " + PRODUCT + ", 'IT-B30-APPLY-" + id + "', NOW(), '"
                + username + "', 'IT probe product', 1, 198.00, 198.00, 198.00, 'IT name', '19900000001',"
                + " '质量问题', '角被压坏', 'member/" + memberId + "/20260926/cc.png', " + status + ", NULL)";
    }

    private String token(String username) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", username).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private String getJson(String url, String token) throws Exception {
        var request = get(url);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        return mockMvc.perform(request).andReturn().getResponse().getContentAsString();
    }

    private static String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":(\"[^\"]*\"|[^,}]+)").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    private static String codeOf(String body) {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(body);
        return m.find() ? m.group(1) : "NO-CODE:" + body;
    }

    // ===== N-1 等级与权益 =====
    @Test
    @DisplayName("N-1：A 拿到自己的等级名与下一级（种子 4=普通/门槛1，成长值 1200 ⇒ 下一档是白金 5000），六个权益是布尔；B 读到的是 B 的")
    void levelCurrentIsPerMember() throws Exception {
        String body = getJson("/member/level/current", token("it_pc_a"));
        assertThat(codeOf(body)).as("响应=%s", body).isEqualTo("200");
        assertThat(body).contains("普通会员");
        assertThat(field(body, "growth")).isEqualTo("1200");
        assertThat(field(body, "levelGrowthPoint")).isEqualTo("1");
        assertThat(body).as("下一档应当是白金会员(5000)").contains("白金会员");
        assertThat(field(body, "nextLevelGrowthPoint")).isEqualTo("5000");
        assertThat(field(body, "growthToNext")).isEqualTo("3800");
        assertThat(field(body, "priviledgeMemberPrice"))
                .as("普通会员的会员价权益在种子里是 0 ⇒ 布尔 false，不是缺席").isEqualTo("false");
        assertThat(field(body, "priviledgeFreeFreight")).isEqualTo("true");

        String bodyB = getJson("/member/level/current", token("it_pc_b"));
        assertThat(bodyB).as("B 当前是黄金会员(门槛1000)而成长值只有 300").contains("黄金会员");
        assertThat(field(bodyB, "nextLevelName"))
                .as("🔴 下一档取的是严格高于 max(本档门槛, 成长值) 的最小档 ⇒ 不能把 B 自己的当前档当下一档").isEqualTo("\"白金会员\"");
        assertThat(field(bodyB, "growthToNext")).isEqualTo("4700");
    }

    // ===== N-2 评价聚合（含判据⑦）=====
    @Test
    @DisplayName("N-2：只算 show_status=1；两条(5★带图 + 2★无图) ⇒ count=2/avg=3.5/goodRate=50.0/picCount=1；没有评价的商品回 null 而不是 0")
    void commentSummaryCountsVisibleOnlyAndIsNullWhenEmpty() throws Exception {
        String body = getJson("/product/commentSummary/" + PRODUCT, null);
        assertThat(codeOf(body)).as("这条口挂 /product/** 是匿名放行的，响应=%s", body).isEqualTo("200");
        assertThat(field(body, "commentCount")).isEqualTo("2");
        assertThat(field(body, "avgStar")).isEqualTo("3.5");
        assertThat(field(body, "goodRate")).isEqualTo("50.0");
        assertThat(field(body, "picCount")).isEqualTo("1");
        // 🔴 「屏蔽那条没进聚合」的证据是数字本身：那条是 5★带图，若被算进来 avg 会变成 4.0、picCount 会变成 2
        // （原先这里断的是 doesNotContain("997713") —— 聚合响应里压根不含评价 id，那是恒真断言，已换掉）

        String empty = getJson("/product/commentSummary/997702", null); // 探针商品段里没人评过
        assertThat(codeOf(empty)).isEqualTo("200");
        assertThat(field(empty, "commentCount"))
                .as("🔴 无评价必须回 null（回 0 会被前端读成「0 分差评」，判据⑦）").isNull();
        assertThat(empty).doesNotContain("avgStar");
    }

    // ===== N-3 我的售后列表与详情 =====
    @Test
    @DisplayName("N-3：列表按会话会员名过滤、带着「哪一单/退多少钱/什么原因」；详情带 proofPics；两者都不回 returnPhone")
    void returnApplyListAndDetailAreScopedToMember() throws Exception {
        String list = getJson("/returnApply/list?pageSize=10&pageNum=1", token("it_pc_a"));
        assertThat(codeOf(list)).as("响应=%s", list).isEqualTo("200");
        assertThat(list).contains("IT-B30-APPLY-" + APPLY_A).contains("质量问题").contains("198.00");
        assertThat(list).as("🔴 B 的申请不许出现在 A 的列表里").doesNotContain(String.valueOf(APPLY_B));
        assertThat(list).as("🔴 列表要能显示「哪一单」：orderSn 必须在（不许照 admin 那条 list 抄字段）")
                .contains("orderSn");

        String detail = getJson("/returnApply/detail/" + APPLY_A, token("it_pc_a"));
        assertThat(codeOf(detail)).isEqualTo("200");
        assertThat(detail).contains("角被压坏").contains("member/" + MEMBER_A + "/20260926/cc.png");

        for (String body : new String[]{list, detail}) {
            assertThat(body).as("🔴 VO 要裁掉 returnPhone（契约点名）").doesNotContain("returnPhone");
        }
    }

    @Test
    @DisplayName("N-3 越权：B 打 A 的详情必须是本仓失败体，读不到内容")
    void returnApplyDetailRejectsForeignMember() throws Exception {
        String body = getJson("/returnApply/detail/" + APPLY_A, token("it_pc_b"));
        assertThat(codeOf(body)).as("响应=%s", body).isEqualTo("500");
        assertThat(body).doesNotContain("角被压坏");
    }

    // ===== N-4 订单角标计数 =====
    @Test
    @DisplayName("N-4：一次问完六个键；已删除单不计、别人的单不计")
    void statusCountBucketsAreScopedAndSkipDeleted() throws Exception {
        String body = getJson("/order/statusCount", token("it_pc_a"));
        assertThat(codeOf(body)).as("响应=%s", body).isEqualTo("200");
        assertThat(field(body, "all")).as("A 有两条未删除单（status 0 与 3），已删除那条不算").isEqualTo("2");
        assertThat(field(body, "unpaid")).isEqualTo("1");
        assertThat(field(body, "unshipped")).as("已删除的那条是 status=1，不许进待发货").isEqualTo("0");
        assertThat(field(body, "received")).isEqualTo("0");
        assertThat(field(body, "done")).isEqualTo("1");
        assertThat(field(body, "closed")).isEqualTo("0");

        String bodyB = getJson("/order/statusCount", token("it_pc_b"));
        assertThat(field(bodyB, "all")).as("B 只有自己那一条").isEqualTo("1");
        assertThat(field(bodyB, "received")).isEqualTo("1");
    }

    // ===== 判据②：鉴权阴性对照（三条要登录的新口）=====
    @Test
    @DisplayName("判据②：不带 token 打 N-1/N-3/N-4 拿到的是 HTTP 200 + body code:401（本仓失败体），而不是数据")
    void anonymousReadsOfMemberScopedEndpointsAreRefused() throws Exception {
        for (String url : new String[]{"/member/level/current", "/returnApply/list?pageSize=10&pageNum=1",
                "/returnApply/detail/" + APPLY_A, "/order/statusCount"}) {
            String body = getJson(url, null);
            assertThat(codeOf(body)).as(url + " 匿名竟然读到了东西，响应=%s", body).isEqualTo("401");
            assertThat(body).doesNotContain("普通会员").doesNotContain("IT-B30");
        }
    }
}
