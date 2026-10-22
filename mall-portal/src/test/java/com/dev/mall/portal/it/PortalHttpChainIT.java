package com.dev.mall.portal.it;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 把 {@code Controller→Service→DAO} 的 HTTP 链路纳入自动化回归：此前这一层只有 curl 黑盒手工验证，
 * 改坏了 CI 不会红。覆盖未登录（200 + code:401）、参数非法（分页上界守卫）、正常读取、限流（真 HTTP 429）、
 * 未注册端点（HTTP 404）各一条。
 *
 * <p>每条反证断言都紧跟一条同上下文的正常请求作对照：只要某条 401 / 404 / 429 其实是全局错配
 * （比如上下文没起来、鉴权被整体关掉、路由全 404），紧跟的那条 {@code /seckill/sessions → 200 + code:200} 就会一起失败，
 * 从而把“环境坏了”和“行为坏了”区分开。
 *
 * <p>测试上下文的关键约束：
 * <ul>
 *   <li>profile 用 {@code it} 而不是 {@code dev}：{@code application-dev.yml} 的
 *       {@code spring.config.import: nacos:mall-portal-dev.yaml} <b>没有 optional: 前缀</b>，
 *       不接 Nacos 就起不来；而测试实例不得注册进共享 Nacos。</li>
 *   <li>{@code sa-token.jwt-secret-key} 是 {@code ${SA_TOKEN_JWT_SECRET}} 且<b>刻意无默认值</b>（缺配置要当场失败）
 *       ⇒ 这里给一枚每次运行都不同的随机串，<b>不在代码里写任何像凭据的字面量</b>。</li>
 *   <li>RabbitMQ 用容器默认 vhost {@code /}，监听容器不自动起（本类不测消费链路）。</li>
 *   <li>三个 {@code @Scheduled} 的间隔推到 1 小时，减少串扰；{@code fixedDelay} 的首次执行仍会在启动后发生一次
 *       （它只是扫容器库里的秒杀表，不影响本类断言）。</li>
 * </ul>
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
class PortalHttpChainIT {

    /** 只给一个「一眼不可能被当成真凭据」的随机串：sa-token 的 jwt 模式要有 key 才起得来上下文 */
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long FIXTURE_SESSION_ID = 970_001L;

    @Autowired
    private MockMvc mockMvc;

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
    void insertOwnSessionRow() {
        MallMysqlContainer.update("DELETE FROM sms_flash_promotion_session WHERE id = " + FIXTURE_SESSION_ID);
        MallMysqlContainer.update("INSERT INTO sms_flash_promotion_session (id, name, start_time, end_time, status, create_time)"
                + " VALUES (" + FIXTURE_SESSION_ID + ", 'IT-SESSION', '01:02:03', '04:05:06', 1, NOW())");
    }

    @AfterEach
    void removeOwnSessionRowAndRules() {
        FlowRuleManager.loadRules(new ArrayList<>());
        MallMysqlContainer.update("DELETE FROM sms_flash_promotion_session WHERE id = " + FIXTURE_SESSION_ID);
    }

    /** 无会员会话时必须是统一响应壳 HTTP 200 + code:401，不是裸 500 */
    @Test
    void anonymousMemberRequestFallsIntoBodyCode401() throws Exception {
        mockMvc.perform(post("/member/coupon/add/" + FIXTURE_SESSION_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401));

        mockMvc.perform(get("/seckill/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    /** 分页上界守卫在真链路里生效（拦截器拦下后返回 CommonResult 壳），且响应声明 UTF-8 */
    @Test
    void oversizedPageSizeIsRejectedByTheGuardBeforeTheControllerRuns() throws Exception {
        mockMvc.perform(get("/seckill/sessions").param("pageSize", "100000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(header().string(org.springframework.http.HttpHeaders.CONTENT_TYPE,
                        org.hamcrest.Matchers.containsString("UTF-8")));

        mockMvc.perform(get("/seckill/sessions").param("pageSize", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    /** 正常读取：只有本测试插入的那一行，要能从 HTTP 一路读回来（证明请求真走到了容器 MySQL 里的 DAO） */
    @Test
    void successfulReadRoundTripsARowOnlyThisTestInserted() throws Exception {
        mockMvc.perform(get("/seckill/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[?(@.sessionId==" + FIXTURE_SESSION_ID + ")].name")
                        .value(org.hamcrest.Matchers.hasItem("IT-SESSION")));
    }

    /**
     * 被限流时保留真 HTTP 429（不包装成 {@code 200 + code}）。
     * 限流资源名用 MVC 原始路径，不含网关前缀。
     * 撤掉规则后同一请求必须立刻回到 200 —— 否则这条 429 可能是别的原因造成的。
     */
    @Test
    void sentinelBlockKeepsRealHttp429AndIsNotWrapped() throws Exception {
        FlowRule rule = new FlowRule("/seckill/sessions")
                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                .setCount(0);
        FlowRuleManager.loadRules(List.of(rule));

        mockMvc.perform(get("/seckill/sessions"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Blocked by Sentinel")));

        FlowRuleManager.loadRules(new ArrayList<>());

        mockMvc.perform(get("/seckill/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    /** dev 专有端点未注册时必须是 HTTP 404（映射不存在），不是被兜底接成 200 + code:500 */
    @Test
    void devOnlyEndpointsAreAbsentAsHttp404() throws Exception {
        mockMvc.perform(post("/order/paySuccess").param("orderSn", "IT-NOT-EXIST"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/seckill/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }
}
