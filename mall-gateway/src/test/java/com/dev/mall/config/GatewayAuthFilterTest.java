package com.dev.mall.config;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.reactor.context.SaReactorSyncHolder;
import cn.dev33.satoken.reactor.filter.SaReactorFilter;
import cn.dev33.satoken.reactor.spring.SaTokenContextRegister;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.json.JSONUtil;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.StpInterfaceImpl;
import com.dev.mall.util.StpMerchantUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 网关鉴权过滤器 {@code SaReactorFilter} 的回归测试：后台前缀的登录强制、会话缺 UserInfo 时的
 * 403 降级（不再 NPE 500）、{@code denyAdminPathWithoutRule} 开关、依赖异常不外泄内部信息、
 * 错误体与 JVM 默认编码解耦，以及 CORS 过滤器与鉴权过滤器的排序。
 *
 * 对应的黑盒验证原本靠 curl，断言依赖共享 Redis 里 auth:pathResourceMap 的内容；这里改为自建
 * 一条已登记规则，并且不启 Nacos、不启下游服务：{@code SaReactorFilter.filter()} 自己会先把
 * exchange 写进 Sa-Token 上下文，所以真实过滤器可以直接用 MockServerWebExchange 驱动。
 */
class GatewayAuthFilterTest {

    private static final String REGISTERED = "/mall-admin/brand/list";
    private static final String UNREGISTERED = "/mall-admin/comment/list";
    private static final String RULE_VALUE = "5:品牌列表";

    private Map<Object, Object> pathResourceMap;
    private RuntimeException dependencyFailure;
    private SaReactorFilter filter;

    /**
     * 路由匹配器由 reactor starter 的 {@code SaTokenContextRegister} 构造器装上（core 里的默认实现抛
     * {@code NotImplException: 未实现具体路由匹配器}）。这里不起 Spring 上下文，就按同一个入口把它装上。
     */
    @BeforeAll
    static void installReactorRouteMatcher() {
        new SaTokenContextRegister();
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOperations = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn((HashOperations) hashOperations);
        pathResourceMap = new LinkedHashMap<>();
        pathResourceMap.put(REGISTERED, RULE_VALUE);
        // dependencyFailure 非 null 时读规则表直接抛异常，用来验证「网关异常不外泄内部信息」那条
        when(hashOperations.entries(anyString())).thenAnswer(invocation -> {
            if (dependencyFailure != null) {
                throw dependencyFailure;
            }
            return pathResourceMap;
        });

        SaTokenConfig config = new SaTokenConfig();
        ReflectionTestUtils.setField(config, "redisTemplate", redisTemplate);
        ReflectionTestUtils.setField(config, "denyAdminPathWithoutRule", false);
        // StpMerchantUtil 用 StpLogicJwtForSimple("merchantLogin")，单测里签令牌需要临时 JWT 密钥（只在本测试内存生效）
        SaManager.getConfig().setJwtSecretKey("it-gateway-merchant-test-secret");
        SaManager.setStpInterface(new StpInterfaceImpl());
        filter = config.getSaReactorFilter(ignoreUrls());
    }

    private IgnoreUrlsConfig ignoreUrls() {
        IgnoreUrlsConfig ignoreUrlsConfig = new IgnoreUrlsConfig();
        ignoreUrlsConfig.setUrls(new ArrayList<>(List.of("/mall-sso/login")));
        return ignoreUrlsConfig;
    }

    /** 在真实过滤器之外先签一枚后台 token：默认 SaTokenDao 是内存实现，不需要 Redis */
    private String mintAdminToken(long loginId, boolean withUserInfo) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/mall-sso/login").build());
        SaReactorSyncHolder.setContext(exchange);
        try {
            StpUtil.login(loginId);
            if (withUserInfo) {
                StpUtil.getSession().set(AuthConstant.STP_ADMIN_INFO,
                        UserDto.builder().id(loginId).permissionList(List.of(RULE_VALUE)).build());
            }
            return StpUtil.getTokenValue();
        } finally {
            SaReactorSyncHolder.clearContext();
        }
    }

    /** 返回 [是否进到了业务链, 响应体] */
    private Object[] drive(String path, String token) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get(path);
        if (token != null) {
            request = request.header("satoken", token);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        boolean[] chained = {false};
        WebFilterChain chain = e -> {
            chained[0] = true;
            return e.getResponse().setComplete();
        };
        filter.filter(exchange, chain).block();
        String body = exchange.getResponse().getBodyAsString().block();
        return new Object[]{chained[0], body == null ? "" : body, exchange};
    }

    /** 在单元测试里签一枚商家令牌：loginType=merchantLogin，与商家面拦截器共用同一份会话命名空间。 */
    private String mintMerchantToken(long loginId) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/mall-sso/login").build());
        SaReactorSyncHolder.setContext(exchange);
        try {
            StpMerchantUtil.stpLogic.login(loginId);
            return StpMerchantUtil.stpLogic.getTokenValue();
        } finally {
            SaReactorSyncHolder.clearContext();
        }
    }

    @Test
    @DisplayName("B-MT1：/mall-merchant/** 要商家令牌；平台令牌打商家面回 403，商家令牌可放行")
    void merchantPathUsesMerchantLoginAndRejectsPlatformToken() {
        String platformToken = mintAdminToken(9201L, true);
        Object[] forbidden = drive("/mall-merchant/merchant/profile", platformToken);
        assertThat((Boolean) forbidden[0]).isFalse();
        assertThat((String) forbidden[1]).contains("\"code\":403");

        String merchantToken = mintMerchantToken(9202L);
        Object[] allowed = drive("/mall-merchant/merchant/profile", merchantToken);
        assertThat((Boolean) allowed[0]).as("阳性对照：有效商家令牌必须能过网关").isTrue();
    }

    @Test
    @DisplayName("B-MT1：商家令牌打 /mall-admin/** 回 403 跨面拒绝，不是当成匿名 401")
    void merchantTokenOnAdminPathIsForbidden() {
        String merchantToken = mintMerchantToken(9203L);
        Object[] result = drive(REGISTERED, merchantToken);
        assertThat((Boolean) result[0]).isFalse();
        assertThat((String) result[1]).contains("\"code\":403");
    }

    @Test
    @DisplayName("T-09 定性：登录层对每个后台前缀都强制，未登录打已登记路径是 401 而不是放行")
    void registeredAdminPathStillRequiresLogin() {
        Object[] result = drive(REGISTERED, null);
        assertThat((Boolean) result[0]).isFalse();
        assertThat((String) result[1]).contains("\"code\":401");
    }

    @Test
    @DisplayName("T-10 反证：会话里没有 adminInfo 时按「无权限」走 403，不再是 NPE 造成的 500")
    void missingSessionUserInfoFallsBackToForbiddenNotNpe() {
        String token = mintAdminToken(9101L, false);
        Object[] forbidden = drive(REGISTERED, token);
        assertThat((Boolean) forbidden[0]).isFalse();
        assertThat((String) forbidden[1]).contains("\"code\":403").doesNotContain("\"code\":500");

        // 对照：同一枚 token、同一条路径，补齐权限码后必须放行——否则上面的 403 可能只是链路坏了，而不是按预期拒绝
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/mall-sso/login").build());
        SaReactorSyncHolder.setContext(exchange);
        try {
            StpUtil.getSessionByLoginId(9101L).set(AuthConstant.STP_ADMIN_INFO,
                    UserDto.builder().id(9101L).permissionList(List.of(RULE_VALUE)).build());
        } finally {
            SaReactorSyncHolder.clearContext();
        }
        Object[] allowed = drive(REGISTERED, token);
        assertThat((Boolean) allowed[0]).isTrue();
    }

    @Test
    @DisplayName("T-09 现状基线：deny 开关关闭时未登记进 ums_resource 的后台路径仍然放行")
    void unregisteredPathPassesWhileDenySwitchIsOff() {
        String token = mintAdminToken(9102L, true);
        Object[] result = drive(UNREGISTERED, token);
        assertThat((Boolean) result[0]).isTrue();
    }

    @Test
    @DisplayName("T-09 修法：deny 开关打开后未登记路径按 403 拒绝，且已登记路径不受影响")
    void unregisteredPathIsDeniedOnceSwitchIsOn() {
        String token = mintAdminToken(9103L, true);
        Object[] result = driveWithDenyOn(UNREGISTERED, token);
        assertThat((Boolean) result[0]).isFalse();
        assertThat((String) result[1]).contains("\"code\":403");

        // 对照：开关打开不影响已登记且有权限的路径
        Object[] allowed = driveWithDenyOn(REGISTERED, token);
        assertThat((Boolean) allowed[0]).isTrue();
    }

    private Object[] driveWithDenyOn(String path, String token) {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOperations = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn((HashOperations) hashOperations);
        when(hashOperations.entries(anyString())).thenReturn(pathResourceMap);
        SaTokenConfig config = new SaTokenConfig();
        ReflectionTestUtils.setField(config, "redisTemplate", redisTemplate);
        ReflectionTestUtils.setField(config, "denyAdminPathWithoutRule", true);
        SaReactorFilter denyOnFilter = config.getSaReactorFilter(ignoreUrls());
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get(path);
        if (token != null) {
            request = request.header("satoken", token);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        boolean[] chained = {false};
        WebFilterChain chain = e -> {
            chained[0] = true;
            return e.getResponse().setComplete();
        };
        denyOnFilter.filter(exchange, chain).block();
        String body = exchange.getResponse().getBodyAsString().block();
        return new Object[]{chained[0], body == null ? "" : body, exchange};
    }

    @Test
    @DisplayName("T-11 反证：鉴权链里的依赖异常只回固定文案，响应体不含 e.getMessage()，且不再手写 ACAO")
    void dependencyFailureLeaksNothingAndTypedBranchesSurvive() {
        dependencyFailure = new RuntimeException("Redis command timed out; jdbc:mysql://10.0.0.7:3306/mall root/pw");
        Object[] result = drive(REGISTERED, mintAdminToken(9104L, true));
        String body = (String) result[1];
        MockServerWebExchange exchange = (MockServerWebExchange) result[2];
        assertThat((Boolean) result[0]).isFalse();
        assertThat(body).doesNotContain("Redis command timed out").doesNotContain("jdbc:mysql").doesNotContain("root/pw");
        // error 处理返回的是已把非 ASCII 转义过的 JSON 串（不再是 CommonResult 对象），
        // 所以中文文案可以逐字断言（改前字节走平台默认字符集，中文没法稳定断言，这正是要修的点）
        String fixed = (String) runWithError(new RuntimeException("内部依赖炸了：连接串 jdbc:mysql://x"));
        assertThat(fixed).contains("\"code\":500");
        assertThat(JSONUtil.parseObj(fixed).getStr("message")).isEqualTo("服务处理异常");
        assertThat(exchange.getResponse().getHeaders().getFirst("Content-Type")).contains("application/json");
        // 错误响应上不该再有手写的 Access-Control-Allow-Origin（CORS 过滤器排序带来的修复，见下面那组用例）
        assertThat(exchange.getResponse().getHeaders().get("Access-Control-Allow-Origin")).isNull();

        // 对照：同一套 error 处理里 401 分支不能被固定文案吃掉
        dependencyFailure = null;
        Object[] unauthorized = drive(REGISTERED, null);
        assertThat((String) unauthorized[1]).contains("\"code\":401");
    }

    /** 直接调过滤器上那枚真实的 error 处理函数，取它返回的已转义 JSON 串做断言 */
    private Object runWithError(Throwable throwable) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(REGISTERED).build());
        SaReactorSyncHolder.setContext(exchange);
        try {
            return filter.error.run(throwable);
        } finally {
            SaReactorSyncHolder.clearContext();
        }
    }

    @Test
    @DisplayName("P-34：鉴权错误体与 JVM 默认编码解耦 —— 非 ASCII 全转义，字节在 GBK/UTF-8 下逐字节相同")
    void errorBodyIsAsciiEscapedSoPlatformCharsetCannotMojibakeIt() {
        // 前置对照：文案本身确实是中文——否则"转义"这条断言在纯英文文案下无意义（恒真断言）
        assertThat(CommonResult.unauthorized(null).getMessage()).contains("暂");
        assertThat(CommonResult.failed("服务处理异常").getMessage()).contains("服务");

        // ① 未知异常分支：响应体必须是纯 ASCII——这样平台编码从此影响不了字节
        String unknown = (String) runWithError(new RuntimeException("内部依赖炸了"));
        assertThat(unknown).matches("\\A[\\x00-\\x7F]*\\z");
        assertThat(JSONUtil.parseObj(unknown).getStr("message")).isEqualTo("服务处理异常");

        // ② 401 分支：Sa-Token 那句中文字面量转义后仍能逐字取回（改前它落在 GBK 字节上，客户端解成 U+FFFD）
        dependencyFailure = null;
        String unauthorized = (String) drive(REGISTERED, null)[1];
        assertThat(unauthorized).matches("\\A[\\x00-\\x7F]*\\z");
        assertThat(JSONUtil.parseObj(unauthorized).getLong("code")).isEqualTo(401L);
        assertThat(JSONUtil.parseObj(unauthorized).getStr("message"))
                .isEqualTo(CommonResult.unauthorized(null).getMessage());

        // ③ 反向校验：ASCII 不许被过度转义（否则响应体变胖、可读性变差）
        assertThat(SaTokenConfig.asciiEscaped("{\"code\":401,\"message\":\"ok\"}"))
                .isEqualTo("{\"code\":401,\"message\":\"ok\"}");
    }

    // ---------- CORS 过滤器要排在鉴权过滤器之前 ----------
    // 上面那组用例是单拿鉴权过滤器跑的，所以「错误响应没有 ACAO」那条断言在排序修前修后都通过；
    // 这里补的是两者串成链之后的形状：鉴权失败时 SaReactorFilter 自己 writeWith 写响应、不再往下走 chain
    //（SaReactorFilter.java:140-142），CORS 过滤器只要排在它后面就永远得不到执行，401 响应体浏览器读不到。

    private CorsWebFilter corsFilter() {
        GlobalCorsConfig config = new GlobalCorsConfig();
        ReflectionTestUtils.setField(config, "allowedOriginPatterns",
                new ArrayList<>(List.of("http://localhost:*", "http://127.0.0.1:*")));
        return config.corsFilter();
    }

    /** 按 WebFlux 装配过滤器时用的同一个排序器排好后串链，跑一次真实请求 */
    private MockServerWebExchange throughOrderedChain(String path, String origin) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("http://localhost:8080" + path);
        if (origin != null) {
            request = request.header("Origin", origin);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        List<WebFilter> ordered = new ArrayList<>(List.of(corsFilter(), filter));
        AnnotationAwareOrderComparator.sort(ordered);
        WebFilterChain chain = e -> e.getResponse().setComplete();
        for (int i = ordered.size() - 1; i >= 0; i--) {
            WebFilter current = ordered.get(i);
            WebFilterChain downstream = chain;
            chain = e -> current.filter(e, downstream);
        }
        chain.filter(exchange).block();
        return exchange;
    }

    @Test
    @DisplayName("P-24 判据①：按 WebFlux 的排序器排，CORS 过滤器落在鉴权过滤器之前")
    void corsFilterSortsBeforeTheAuthFilter() {
        List<WebFilter> ordered = new ArrayList<>(List.of(corsFilter(), filter));
        AnnotationAwareOrderComparator.sort(ordered);
        assertThat(ordered.get(0)).isInstanceOf(CorsWebFilter.class);
        assertThat(ordered.get(1)).isSameAs(filter);
    }

    @Test
    @DisplayName("P-24 判据②：串成链后，未登录的 401 响应体上带着唯一一枚 ACAO")
    void unauthorizedResponseBodyIsReadableCrossOrigin() {
        MockServerWebExchange exchange = throughOrderedChain(REGISTERED, "http://localhost:5175");
        // 对照：可读性修好了不等于鉴权放开了——401 必须还在
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("\"code\":401");
        assertThat(exchange.getResponse().getHeaders().get("Access-Control-Allow-Origin")).hasSize(1);
        assertThat(exchange.getResponse().getHeaders().getFirst("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5175");
        assertThat(exchange.getResponse().getHeaders().getFirst("Access-Control-Allow-Credentials")).isEqualTo("true");
    }

    @Test
    @DisplayName("P-24 判据③反证：清单外 Origin 依旧拿不到 ACAO；不带 Origin 的服务端调用照旧进鉴权")
    void unlistedOriginGetsNoAcaoAndServerToServerCallIsUnchanged() {
        MockServerWebExchange evil = throughOrderedChain(REGISTERED, "http://evil.example");
        assertThat(evil.getResponse().getHeaders().get("Access-Control-Allow-Origin")).isNull();
        // 排在前面带来的行为变化：清单外来源在 CORS 这一层就被 403，不再先撞鉴权回 401。
        // 两条支路浏览器都读不到内容，安全性不变；带 Origin 的只有浏览器，所以服务端调用与 IT 不受影响。
        assertThat(evil.getResponse().getStatusCode().value()).isEqualTo(403);

        MockServerWebExchange noOrigin = throughOrderedChain(REGISTERED, null);
        assertThat(noOrigin.getResponse().getHeaders().get("Access-Control-Allow-Origin")).isNull();
        assertThat(noOrigin.getResponse().getBodyAsString().block()).contains("\"code\":401");
    }
}
