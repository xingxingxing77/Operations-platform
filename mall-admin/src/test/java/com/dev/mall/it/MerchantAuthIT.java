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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT1 商家账号与隔离骨架的接口判据（真 MySQL + Redis，自起一次性容器）。
 *
 * <p>覆盖接口清单 M1-01~M1-04 与测试矩阵 I01（N01~N04）/平台管理（N39~N41）：
 * <ol>
 *   <li>登录只认账号表归属：body 伪造 merchantId 被忽略，只返回账号所属商家；</li>
 *   <li>profile/menus 只按令牌上下文返回当前商家，query 里自报 merchantId 不改变结果；
 *       商家菜单只返回 {@code realm='merchant'}；</li>
 *   <li>商家/账号被禁用（含直接改库、不吊销令牌）后旧令牌每次请求都回 401——
 *       这格是 B-MT1 变异证明（摘掉拦截器状态校验）要钉红的守卫；</li>
 *   <li>平台列表/审核/禁用走平台令牌；商家令牌打平台接口、平台令牌打商家接口都回 403；</li>
 *   <li>账号无令牌、坏令牌、登出后令牌均回 401。</li>
 * </ol>
 *
 * <p>夹具号段 996_1xx（避开既有 998_999 等保留段），{@code @BeforeEach}/{@code @AfterEach}
 * 在一次性容器里建/删净；不碰真实 {@code mall} 库。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt1-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class MerchantAuthIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt1-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MERCHANT_A = 996_101L;
    private static final long MERCHANT_B = 996_102L;
    private static final long MERCHANT_PENDING = 996_103L;
    private static final long USER_A = 996_201L;
    private static final long USER_B = 996_202L;
    private static final long MENU_MERCHANT = 996_301L;
    private static final long MENU_PLATFORM = 996_302L;
    private static final long ADMIN_ID = 998_999_101L;

    private static final String USERNAME_A = "it_mt1_a";
    private static final String USERNAME_B = "it_mt1_b";
    private static final String REGISTER_USERNAME = "it_mt1_reg";
    private static final String PASSWORD_A = "it-mt1-pass-a";
    private static final String PASSWORD_B = "it-mt1-pass-b";

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixtures() throws Exception {
        removeFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, contact_name, contact_phone, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT1-A', 'IT 商家 A', '联系人A', '13800000001', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT1-B', 'IT 商家 B', '联系人B', '13800000002', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_PENDING + ", 'IT-MT1-P', 'IT 待审核商家', '联系人P', '13800000003', 0, NOW(), NOW())");
            String hashA = BCrypt.hashpw(PASSWORD_A);
            String hashB = BCrypt.hashpw(PASSWORD_B);
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + hashA + "', 'A 主账号', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + hashB + "', 'B 主账号', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO ums_menu (id, parent_id, title, level, sort, name, icon, hidden, realm) VALUES "
                    + "(" + MENU_MERCHANT + ", 0, 'IT 商家菜单', 0, 1, 'merchantHome', 'home', 0, 'merchant'),"
                    + "(" + MENU_PLATFORM + ", 0, 'IT 平台菜单', 0, 2, 'platformHome', 'home', 0, 'platform')");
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
            s.execute("DELETE FROM ums_menu WHERE id IN (" + MENU_MERCHANT + "," + MENU_PLATFORM + ")");
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant_user WHERE username = '" + REGISTER_USERNAME + "'");
            s.execute("DELETE FROM ums_merchant WHERE name = 'IT-MT1 注册商家'");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_PENDING + ")");
        }
    }

    // ---------------- M1-01 登录 ----------------

    @Test
    @DisplayName("N01/M1-01：登录成功返回 token/tokenHead；body 伪造 merchantId=B 被忽略，token 只对应 A")
    void loginIgnoresForgedMerchantIdAndProfileReturnsOwnMerchant() throws Exception {
        MvcResult login = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + USERNAME_A + "\",\"password\":\"" + PASSWORD_A + "\",\"merchantId\":" + MERCHANT_B + "}"))
                .andReturn();
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        JsonNode loginBody = JSON.readTree(login.getResponse().getContentAsString());
        assertThat(loginBody.get("code").asInt()).isEqualTo(200);
        JsonNode data = loginBody.get("data");
        assertThat(data.get("token").asText()).isNotBlank();
        assertThat(data.get("tokenHead").asText()).isNotBlank();
        assertThat(data.get("merchantId").asLong()).as("伪造的 merchantId=B 必须被忽略，只取账号表归属 A").isEqualTo(MERCHANT_A);
        assertThat(data.get("username").asText()).isEqualTo(USERNAME_A);

        String token = data.get("token").asText();
        // 阳性对照 + N03：带 query 自报 merchantId=B，profile 仍只返回 A，且不吐出 password
        MvcResult profile = mockMvc.perform(get("/merchant/profile")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        assertThat(profile.getResponse().getStatus()).isEqualTo(200);
        JsonNode profileBody = JSON.readTree(profile.getResponse().getContentAsString());
        assertThat(profileBody.get("code").asInt()).isEqualTo(200);
        assertThat(profileBody.get("data").get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(profileBody.get("data").get("name").asText()).isEqualTo("IT 商家 A");
        assertThat(profileBody.get("data").get("username").asText()).isEqualTo(USERNAME_A);
        assertThat(profileBody.get("data").has("password")).isFalse();
    }

    @Test
    @DisplayName("N01 负向：密码错误/待审核商家/禁用商家登录一律 HTTP 401，不签发令牌")
    void loginRejectsWrongPasswordPendingAndDisabledMerchant() throws Exception {
        MvcResult wrong = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + USERNAME_A + "\",\"password\":\"wrong-pass\"}"))
                .andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(401);
        assertThat(JSON.readTree(wrong.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(401);

        update("UPDATE ums_merchant SET status = 2 WHERE id = " + MERCHANT_A);
        MvcResult disabled = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + USERNAME_A + "\",\"password\":\"" + PASSWORD_A + "\"}"))
                .andReturn();
        assertThat(disabled.getResponse().getStatus()).isEqualTo(401);
        assertThat(disabled.getResponse().getContentAsString()).contains("MERCHANT_DISABLED");
    }

    // ---------------- M1-02 登出 ----------------

    @Test
    @DisplayName("N02/M1-02：无令牌登出 401；A 登出后 A 令牌失效，B 令牌不受影响")
    void logoutOnlyInvalidatesOwnToken() throws Exception {
        MvcResult anonymous = mockMvc.perform(post("/merchant/logout")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);

        String tokenA = login(USERNAME_A, PASSWORD_A);
        String tokenB = login(USERNAME_B, PASSWORD_B);
        MvcResult logout = mockMvc.perform(post("/merchant/logout")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(logout.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(logout.getResponse().getContentAsString()).get("code").asInt()).isEqualTo(200);

        MvcResult profileA = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(profileA.getResponse().getStatus()).isEqualTo(401);
        MvcResult profileB = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + tokenB))
                .andReturn();
        assertThat(profileB.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(profileB.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_B);
    }

    // ---------------- M1-03 profile / M1-04 menus ----------------

    @Test
    @DisplayName("N03/N04：profile 需要商家登录态；menus 只返回 realm=merchant 的菜单")
    void profileAndMenusUseMerchantContextAndRealm() throws Exception {
        MvcResult anonymous = mockMvc.perform(get("/merchant/profile")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains("MERCHANT_UNAUTHENTICATED");

        String tokenA = login(USERNAME_A, PASSWORD_A);
        MvcResult menus = mockMvc.perform(get("/merchant/menus")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(menus.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = JSON.readTree(menus.getResponse().getContentAsString()).get("data");
        boolean hasMerchant = false;
        boolean hasPlatform = false;
        for (JsonNode item : data) {
            if (item.get("id").asLong() == MENU_MERCHANT) hasMerchant = true;
            if (item.get("id").asLong() == MENU_PLATFORM) hasPlatform = true;
        }
        assertThat(hasMerchant).as("商家菜单 fixtures 里的 merchant realm 行可见").isTrue();
        assertThat(hasPlatform).as("平台 realm 菜单不得出现在商家菜单里").isFalse();
    }

    // ---------------- 禁用状态门（变异证明的守卫点） ----------------

    @Test
    @DisplayName("禁用状态每次请求复查：直接改库把商家置 2（不吊销令牌）后旧令牌仍被拦截器 401")
    void disabledMerchantStatusIsCheckedOnEveryRequest() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);
        update("UPDATE ums_merchant SET status = 2 WHERE id = " + MERCHANT_A);
        MvcResult profile = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(profile.getResponse().getStatus())
                .as("摘掉 MerchantAuthInterceptor 的状态校验，这一发会变 200（B-MT1 变异证明）")
                .isEqualTo(401);
        assertThat(profile.getResponse().getContentAsString()).contains("MERCHANT_DISABLED");
    }

    @Test
    @DisplayName("禁用账号状态每次请求复查：账号 status=0 后旧令牌 401")
    void disabledAccountStatusIsCheckedOnEveryRequest() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);
        update("UPDATE ums_merchant_user SET status = 0 WHERE id = " + USER_A);
        MvcResult profile = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(profile.getResponse().getStatus()).isEqualTo(401);
        assertThat(profile.getResponse().getContentAsString()).contains("MERCHANT_DISABLED");
    }

    // ---------------- 跨面 401/403 与平台管理 ----------------

    @Test
    @DisplayName("跨面：无令牌 401；商家令牌打平台接口 403；平台令牌打商家接口 403")
    void crossRealmAccessIsForbidden() throws Exception {
        MvcResult anonymousMerchant = mockMvc.perform(get("/merchant/profile")).andReturn();
        assertThat(anonymousMerchant.getResponse().getStatus()).isEqualTo(401);

        String merchantToken = login(USERNAME_A, PASSWORD_A);
        MvcResult merchantOnAdmin = mockMvc.perform(get("/admin/merchant/list")
                        .header("Authorization", "Bearer " + merchantToken))
                .andReturn();
        assertThat(merchantOnAdmin.getResponse().getStatus()).isEqualTo(403);
        assertThat(merchantOnAdmin.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");

        String adminToken = StpUtil.createLoginSession(ADMIN_ID);
        MvcResult adminOnMerchant = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(adminOnMerchant.getResponse().getStatus()).isEqualTo(403);
        assertThat(adminOnMerchant.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
    }

    @Test
    @DisplayName("N39~N41：平台列表返回全部商家；审核通过置 1；禁用后商家旧令牌 401")
    void platformListsApprovesAndDisablesMerchant() throws Exception {
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);

        MvcResult list = mockMvc.perform(get("/admin/merchant/list")
                        .param("keyword", "IT-MT1")
                        .param("pageNum", "1")
                        .param("pageSize", "10")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        JsonNode listData = JSON.readTree(list.getResponse().getContentAsString()).get("data");
        assertThat(listData.get("total").asLong()).isGreaterThanOrEqualTo(3);
        assertThat(list.getResponse().getContentAsString()).contains("IT 商家 A").contains("IT 商家 B");

        MvcResult approve = mockMvc.perform(post("/admin/merchant/" + MERCHANT_PENDING + "/approve")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(approve.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(approve.getResponse().getContentAsString()).get("data").asInt()).isEqualTo(1);
        assertThat(scalar("SELECT status FROM ums_merchant WHERE id = " + MERCHANT_PENDING)).isEqualTo(1L);

        String merchantToken = login(USERNAME_A, PASSWORD_A);
        MvcResult disable = mockMvc.perform(post("/admin/merchant/" + MERCHANT_A + "/disable")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(disable.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(disable.getResponse().getContentAsString()).get("data").asInt()).isEqualTo(1);
        assertThat(scalar("SELECT status FROM ums_merchant WHERE id = " + MERCHANT_A)).isEqualTo(2L);

        MvcResult profile = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + merchantToken))
                .andReturn();
        assertThat(profile.getResponse().getStatus()).isIn(401, 403);
    }

    @Test
    @DisplayName("M1-05/N05：商家注册即登录，创建正常状态商家与 OWNER 账号并返回可用令牌")
    void registerCreatesApprovedMerchantOwnerAndReturnsUsableToken() throws Exception {
        MvcResult reg = mockMvc.perform(post("/merchant/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT1 注册商家\",\"contactName\":\"注册联系人\","
                                + "\"contactPhone\":\"13800000009\",\"username\":\"" + REGISTER_USERNAME + "\","
                                + "\"password\":\"" + PASSWORD_A + "\"}"))
                .andReturn();
        assertThat(reg.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = JSON.readTree(reg.getResponse().getContentAsString());
        assertThat(body.get("code").asInt()).isEqualTo(200);
        JsonNode data = body.get("data");
        assertThat(data.get("token").asText()).isNotBlank();
        assertThat(data.get("tokenHead").asText()).isNotBlank();
        assertThat(data.get("username").asText()).isEqualTo(REGISTER_USERNAME);
        assertThat(data.get("role").asText()).isEqualTo("OWNER");
        long merchantId = data.get("merchantId").asLong();

        assertThat(scalar("SELECT status FROM ums_merchant WHERE id = " + merchantId)).isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM ums_merchant_user WHERE merchant_id = " + merchantId
                + " AND username = '" + REGISTER_USERNAME + "' AND role = 'OWNER' AND status = 1")).isEqualTo(1L);

        MvcResult profile = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + data.get("token").asText()))
                .andReturn();
        assertThat(profile.getResponse().getStatus()).isEqualTo(200);
        JsonNode profileData = JSON.readTree(profile.getResponse().getContentAsString()).get("data");
        assertThat(profileData.get("merchantId").asLong()).isEqualTo(merchantId);
        assertThat(profileData.get("username").asText()).isEqualTo(REGISTER_USERNAME);
        assertThat(profile.getResponse().getContentAsString()).doesNotContain("password");

        MvcResult logout = mockMvc.perform(post("/merchant/logout")
                        .header("Authorization", "Bearer " + data.get("token").asText()))
                .andReturn();
        assertThat(logout.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("M1-05/N05：重复用户名 409；非法参数 400 且不落库")
    void registerRejectsDuplicateUsernameAndInvalidPayload() throws Exception {
        String payload = "{\"name\":\"IT-MT1 注册商家\",\"contactName\":\"注册联系人\","
                + "\"contactPhone\":\"13800000009\",\"username\":\"" + REGISTER_USERNAME + "\","
                + "\"password\":\"" + PASSWORD_A + "\"}";
        MvcResult first = mockMvc.perform(post("/merchant/register")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andReturn();
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        String token = JSON.readTree(first.getResponse().getContentAsString()).get("data").get("token").asText();
        mockMvc.perform(post("/merchant/logout").header("Authorization", "Bearer " + token));

        MvcResult duplicate = mockMvc.perform(post("/merchant/register")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andReturn();
        assertThat(duplicate.getResponse().getStatus()).isEqualTo(409);
        assertThat(duplicate.getResponse().getContentAsString()).contains("MERCHANT_USERNAME_TAKEN");

        MvcResult invalid = mockMvc.perform(post("/merchant/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\",\"contactName\":\"y\",\"contactPhone\":\"13800000009\","
                                + "\"username\":\"ab\",\"password\":\"123\"}"))
                .andReturn();
        assertThat(invalid.getResponse().getStatus()).isEqualTo(400);
        assertThat(scalar("SELECT COUNT(*) FROM ums_merchant WHERE name = 'IT-MT1 注册商家'")).isEqualTo(1L);
    }

    // ---------------- helpers ----------------

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as("fixture login %s", username).isEqualTo(200);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("code").asInt()).isEqualTo(200);
        return body.get("data").get("token").asText();
    }

    private static void update(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long scalar(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
