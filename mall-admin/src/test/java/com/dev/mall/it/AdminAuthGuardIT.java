package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批28 · 后台登录守卫（T-13 代码面）—— 变更单 {@code docs/backend/admin-auth-change-order.md} 第 5 节的五条判据。
 *
 * <p>被测物 = {@code AdminAuthWebConfig}：mall-admin 自身对**直连端口**（不经网关）补登录校验。
 * 经网关 {@code :8201} 那条由 mall-gateway 的 SaTokenConfig 守，不在本类范围。
 *
 * <p>🔴 本类<b>不</b> import {@code AdminItAuthSeam}：它测的就是"没有登录态"那一侧
 * （四张业务 IT 默认带登录态是为了继续钉业务守卫，见 seam 类注释）。
 *
 * <p>失败体口径：直连这条要的是<b>真 HTTP 401</b>（不是经网关那条的 HTTP 200 + body code:401）——
 * 判据 1/2/5 的断言里 http 状态与 body 码都读，缺一个都不算。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b28-admin-auth-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class AdminAuthGuardIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b28-" + UUID.randomUUID();

    /** 测试用管理员 id：998_999_xxx 段是本仓 IT 夹具的保留段，不与种子 ums_admin 冲突 */
    private static final long IT_ADMIN_ID = 998_999_002L;

    /** 本拦截器的拒绝文案 —— 用它把"被登录守卫拒"与"被内部凭据守卫拒"区分开 */
    private static final String DENY_TEXT = "缺少后台登录态";
    private static final String INTERNAL_CREDENTIAL_TEXT = "缺少内部凭据";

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

    // ===== 判据 1 =====
    @Test
    @DisplayName("判据1：匿名 GET /product/list ⇒ 真 HTTP 401 + body code 401")
    void anonymousRequestIsRejectedWithReal401() throws Exception {
        MvcResult result = mockMvc.perform(get("/product/list")).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("直连这条要的是真 HTTP 401（程序化可判别），不是网关那条的 200+body 码")
                .isEqualTo(401);
        assertThat(result.getResponse().getContentAsString())
                .contains("\"code\":401").contains(DENY_TEXT);
    }

    // ===== 判据 2 =====
    @Test
    @DisplayName("判据2：带伪造 token ⇒ 401（不是 500 —— 畸形 JWT 也不许冒到兜底异常处理）")
    void forgedTokenIsRejected() throws Exception {
        MvcResult result = mockMvc.perform(get("/product/list")
                        .header("Authorization", "Bearer not-a-real-token"))
                .andReturn();
        assertThat(result.getResponse().getStatus())
                .as("伪造/畸形 token 是「没带可用凭据」，语义 401；500 会把它暴露成服务端错误")
                .isEqualTo(401);
        assertThat(result.getResponse().getContentAsString()).contains(DENY_TEXT);
    }

    // ===== 判据 3（阳性对照）=====
    @Test
    @DisplayName("判据3（阳性对照）：真会话 token ⇒ 同一发 GET /product/list 通过")
    void authenticatedRequestPasses() throws Exception {
        String token = StpUtil.createLoginSession(IT_ADMIN_ID);
        MvcResult result = mockMvc.perform(get("/product/list")
                        .header("Authorization", "Bearer " + token)
                        .param("pageNum", "1")
                        .param("pageSize", "5"))
                .andReturn();
        assertThat(result.getResponse().getStatus())
                .as("阳性对照：没这条，「匿名 401」就分不清是守卫生效还是路由/上下文坏了")
                .isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("\"code\":200");
    }

    // ===== 判据 4a =====
    @Test
    @DisplayName("判据4a：/admin/login 无登录态不被本拦截器拒（进到参数层：400 而非鉴权 401）")
    void loginEndpointIsWhitelisted() throws Exception {
        MvcResult result = mockMvc.perform(post("/admin/login")).andReturn(); // 刻意不带 body
        assertThat(result.getResponse().getStatus())
                .as("白名单：拿 token 的那一发不能被自己守死")
                .isNotEqualTo(401);
        assertThat(result.getResponse().getContentAsString()).doesNotContain(DENY_TEXT);
    }

    // ===== 判据 4b =====
    @Test
    @DisplayName("判据4b：/internal/** 无登录态时，拒它的是内部凭据守卫（文案可判别）")
    void internalPathFallsToInternalCredentialGuard() throws Exception {
        MvcResult result = mockMvc.perform(get("/internal/product/index-sync/failures")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .as("白名单生效的可判别证据：若 /internal/** 被登录守卫拦，文案会是「" + DENY_TEXT + "」")
                .contains(INTERNAL_CREDENTIAL_TEXT)
                .doesNotContain(DENY_TEXT);
    }

    // ===== 判据 4c =====
    @Test
    @DisplayName("判据4c：/actuator/health 无登录态可达（非 401）")
    void actuatorHealthIsWhitelisted() throws Exception {
        MvcResult result = mockMvc.perform(get("/actuator/health")).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("探针/编排要用；除它以外的 actuator 端点收口后需要登录态（见 AdminAuthWebConfig 类注释）")
                .isNotEqualTo(401);
    }

    // ===== 判据 4d（批A · 2026-10-02 审查修复）=====
    @Test
    @DisplayName("判据4d（批A）：匿名 POST /actuator/loggers ⇒ 不可写（唯一写面已从 web exposure 摘掉）")
    void anonymousActuatorLoggersIsNotWritable() throws Exception {
        // 🔴 批A 一手读数（本类探针跑出后固化，见 logs/2026-10-02-*）：
        //    GET /actuator/info => 200、GET /actuator/metrics => 200（MVC HandlerInterceptor 覆盖不到 actuator；
        //    与 javap 证据一致：Boot 的 WebMvcEndpointManagementContextConfiguration 不给端点映射挂用户拦截器）；
        //    POST /actuator/loggers（已从 exposure 摘掉、端点不存在）=> 401（经 /error 兜底被登录守卫接住）。
        //    ⚠️ 批231 起 /error 已从守卫白名单排除：真实容器的 ERROR 分发那趟没有 Sa-Token 上下文，
        //    拦它会把任意错误放大成 Tomcat HTML 500（批88/231 实测）⇒ 本档现在应是 404（带 ERROR 属性的
        //    正常错误分发），断言 isIn(401,404) 同时接住改前/改后两态——本条钉的是安全性质「不可写」。
        //    本判据钉的是安全性质：匿名不许拿到 200（能改日志级别）。
        MvcResult result = mockMvc.perform(post("/actuator/loggers/com.dev.mall")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"configuredLevel\":\"TRACE\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus())
                .as("改前匿名可写（200，能把日志级别改成 TRACE）；401/404 都是「不可写」的合格形状")
                .isIn(401, 404);
    }

    // ===== 判据 5 =====
    @Test
    @DisplayName("判据5：匿名 DELETE /sku/delete/… 由「匿名可写」变 401；带登录态才走到业务层")
    void anonymousSkuDeleteIsRejectedWhileAuthenticatedReachesBusiness() throws Exception {
        MvcResult anonymous = mockMvc.perform(delete("/sku/delete/998801/998801")).andReturn();
        assertThat(anonymous.getResponse().getStatus())
                .as("D52 代价①：改前这条匿名可写（能删到业务层），改后必须止于 401")
                .isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains(DENY_TEXT);

        String token = StpUtil.createLoginSession(IT_ADMIN_ID);
        MvcResult authed = mockMvc.perform(delete("/sku/delete/998801/998801")
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        assertThat(authed.getResponse().getStatus())
                .as("阳性对照：带登录态要能穿过守卫到业务层（该 id 不存在 ⇒ 业务体失败码，但 HTTP 200、不是 401）")
                .isEqualTo(200);
        assertThat(authed.getResponse().getContentAsString()).doesNotContain(DENY_TEXT);
    }

    // ===== 判据 6（批231）=====
    @Test
    @DisplayName("判据6：GET /error 不被登录守卫拒（真实容器的 ERROR 分发那趟 Sa-Token 上下文未初始化，拦它会把任意错误放大成 HTML 500）")
    void errorDispatchIsNotInterceptedByLoginGuard() throws Exception {
        // 批88 真后端实测的机制（栈：AdminAuthWebConfig$AdminLoginInterceptor.preHandle:85 ←
        // StandardHostValve.custom → ApplicationDispatcher.forward → /error）：
        // 错误一旦落到容器的 ERROR 分发，Sa-Token 上下文没人再初始化，checkLogin 直接抛
        // SaTokenContextException ⇒ 客户端拿到的是 Tomcat HTML 500（两支 type=NaN 的 400 与 feign 503 均复现）。
        // MockMvc 这层没有容器分发，改前会走成"守卫 401"（见判据 4d 的批A 读数）——本条钉的是
        // **/error 不再被守卫接住**：改前 401+文案，改后放行到 /error 自己的处理（状态码不作数）。
        MvcResult result = mockMvc.perform(get("/error")).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("改前：/error 被守卫接住 ⇒ 401（而真实容器同一拦截会 500/HTML）；改后：不属于守卫管的面")
                .isNotEqualTo(401);
        assertThat(result.getResponse().getContentAsString())
                .as("守卫文案不许出现 —— 出现即说明 /error 又被拦了")
                .doesNotContain(DENY_TEXT);
    }
}