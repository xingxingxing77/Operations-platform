package com.dev.mall.it;

import com.dev.mall.feign.PortalOpsClient;

import com.sun.net.httpserver.HttpServer;
import feign.FeignException;
import feign.RequestInterceptor;
import feign.Response;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.openfeign.FeignClientFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-M7l：收口 §5-**7f-D** 遗留的两格 🟡（MO-M7h 时如实标「未实测」）。
 *
 * <p><b>为什么需要本类</b>：{@code OpsRepairGatewayIT} 刻意<b>不起 Spring</b>（直构网关 + 桩客户端，最快最精确），
 * 它的组 9/组 10 拿 {@code new PortalOpsClient.FeignConfig().portalOpsErrorDecoder()} <b>直构</b>解码器
 * ⇒ 只能证明「这段解码逻辑对」，<b>证不了</b>「真跑起来时 Feign 子上下文里用的就是这枚解码器」。
 * 而后者的失效形状很安静：{@code @FeignClient(configuration=…)} 一旦没被 Feign 认下（或被全局配置盖掉），
 * 7f-D 的修复在运行期就是死代码，而组 9/组 10 照样全绿。
 *
 * <p>所以本类钉两件事（零新增依赖：HTTP 桩用 JDK 自带 {@code com.sun.net.httpserver}）：
 * <ol>
 *   <li><b>装配面</b>：从 {@code FeignClientFactory} 取 {@code contextId=portalOps} 的子上下文，
 *       断言 {@code Retryer}/{@code RequestInterceptor}/{@code ErrorDecoder} 三枚 bean 就是 {@code FeignConfig} 那三枚；</li>
 *   <li><b>真 HTTP 面</b>：把客户端 url 指到本进程内的 HTTP 桩，走<b>真套接字</b>过 Feign 全栈 ⇒
 *       409 契约信封真被解成 {@code ContractRejectionException}、200 正常回、5xx 与非信封 4xx <b>不</b>被认领、
 *       内部令牌头真发出。</li>
 * </ol>
 *
 * <p>🔴 <b>变异锚点</b>：摘掉 {@code PortalOpsClient} 上 {@code @FeignClient(configuration = PortalOpsClient.FeignConfig.class)}
 * 的 {@code configuration} 属性（源码 sha256 {@code fbe5a132…5eda} → {@code 1d764d6c…f6cb}）⇒ <b>实测恰红 3 格</b>：
 * ①②（子上下文里查不到三枚 bean / 查不到解码器）+ ③ 的 409 那条；三条阳性对照（200 正常回、
 * 5xx 不被认领、非信封 4xx 不被认领）<b>保持全绿</b>。⇒ 本类真钉的是「Feign 有没有把 {@code FeignConfig} 认成子上下文」。
 * <b>每刀按字节还原 + sha256 回读（还原后 = 变异前）</b>。
 *
 * <p>⚠️ 本类<b>不</b>覆盖「跨服务全栈 409」（portal 真服务 + 真计划链路）——那条要端到端到 {@code execute} 步，
 * 现受 §5-**7f-E**（黄线待拍）阻塞 ⇒ 那一格仍标 🟡，⛔ 不因本类转绿。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        // 🔴 profile 用 it 绕开 application-dev.yml:14 那条没有 optional: 前缀的 spring.config.import: nacos:
        //    （否则本机不起 nacos 时上下文在 config data 阶段就 fail-loud，形状同 MinioUploadEchoIT/ActionRegistryIT）
        // FeignConfig 的 internalTokenRequestInterceptor 用不带默认值的 ${mall.internal.token}（fail-loud）
        "mall.internal.token=it-m7l-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@DisplayName("MO-M7l：Feign 子上下文真取到 PortalOpsClient.FeignConfig 三枚 bean + 真 HTTP 契约信封解码")
class PortalOpsClientFeignWiringIT {

    /** portal 侧 4xx 契约信封的真实形状（`InternalOpsReconcileController.envelope`：{@code {code,message,data}}）。 */
    private static final String ENVELOPE_409 = "{\"code\":409,\"message\":\"CAS_ZERO_ROW\","
            + "\"data\":{\"code\":\"CONCURRENT_STATE_CHANGE\",\"failed\":[\"CAS_ZERO_ROW\"]}}";
    private static final String ENVELOPE_200 = "{\"code\":0,\"message\":\"ok\","
            + "\"data\":{\"result\":\"RECONCILED\",\"order_status\":1}}";
    private static final String NON_ENVELOPE_4XX = "<html><body>502 Bad Gateway</body></html>";
    private static final String TOKEN = "it-m7l-placeholder-not-a-secret";

    /** 桩的三种可编程行为（判据顺序执行，用可变静态位切换，⛔ 不并行）。 */
    private static volatile int stubStatus = 200;
    private static volatile String stubBody = ENVELOPE_200;
    private static volatile String stubContentType = "application/json";

    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicReference<String> LAST_TOKEN = new AtomicReference<>();
    private static HttpServer server;

    @Autowired
    private FeignClientFactory feignClientFactory;

    @Autowired
    private PortalOpsClient portalOpsClient;

    @DynamicPropertySource
    static void feignUrl(DynamicPropertyRegistry registry) throws Exception {
        startStub();
        // contextId=portalOps ⇒ 覆盖 @FeignClient(name="mall-portal") 的地址解析（⛔ 不走服务发现）
        registry.add("spring.cloud.openfeign.client.config.portalOps.url",
                () -> "http://127.0.0.1:" + server.getAddress().getPort());
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @BeforeAll
    static void reset() {
        CALLS.set(0);
    }

    @AfterAll
    static void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void startStub() throws Exception {
        if (server != null) {
            return;
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/ops/reconcile/order-payment", exchange -> {
            CALLS.incrementAndGet();
            LAST_TOKEN.set(exchange.getRequestHeaders().getFirst("X-Mall-Internal-Token"));
            byte[] body = stubBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", stubContentType);
            exchange.sendResponseHeaders(stubStatus, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    private static void program(int status, String body, String contentType) {
        stubStatus = status;
        stubBody = body;
        stubContentType = contentType;
        CALLS.set(0);
        LAST_TOKEN.set(null);
    }

    private Map<String, Object> invoke() {
        return portalOpsClient.reconcileOrderPayment("7:reconcile_order_payment:1",
                Map.of("order_id", 9000011, "expect_amount", "10.00", "plan_id", 7L, "execution_id", 1L));
    }

    // ------------------------------------------------------------------
    // 装配面：三枚 bean 真在 portalOps 子上下文里
    // ------------------------------------------------------------------

    @Test
    @DisplayName("① 装配：Feign 子上下文 portalOps 里就是 FeignConfig 那三枚 bean（⛔ 不是全局默认）")
    void childContextTakesFeignConfigBeans() {
        assertThat(feignClientFactory.getInstance("portalOps", Retryer.class))
                .as("0 重试是 FeignConfig 声明的实例本身")
                .isSameAs(Retryer.NEVER_RETRY);
        assertThat(feignClientFactory.getInstance("portalOps", RequestInterceptor.class))
                .as("内部令牌头拦截器")
                .isNotNull();
        assertThat(feignClientFactory.getInstance("portalOps", ErrorDecoder.class))
                .as("7f-D 那枚解码器（若 configuration= 没被 Feign 认下，这里会抛 NoSuchBeanDefinition）")
                .isNotNull();
    }

    @Test
    @DisplayName("② 装配：该解码器对 4xx 契约信封抛 ContractRejectionException（用**子上下文取出的**那枚）")
    void wiredDecoderClaimsFourXxEnvelope() {
        ErrorDecoder wired = feignClientFactory.getInstance("portalOps", ErrorDecoder.class);
        Exception decoded = wired.decode("PortalOpsClient#reconcileOrderPayment", synthetic(409, ENVELOPE_409));
        assertThat(decoded).isInstanceOf(PortalOpsClient.ContractRejectionException.class);
        assertThat(((PortalOpsClient.ContractRejectionException) decoded).contractBody().get("code"))
                .as("信封原样带回（网关继续走既有的 body.code 分支）")
                .isEqualTo(409);
    }

    // ------------------------------------------------------------------
    // 真 HTTP 面：过真套接字 + Feign 全栈
    // ------------------------------------------------------------------

    @Test
    @DisplayName("③ 真 HTTP：409 契约信封 ⇒ ContractRejectionException（信封逐字带回）")
    void realHttp409BecomesContractRejection() {
        program(409, ENVELOPE_409, "application/json");
        assertThatThrownBy(this::invoke)
                .isInstanceOf(PortalOpsClient.ContractRejectionException.class)
                .satisfies(e -> assertThat(((PortalOpsClient.ContractRejectionException) e).contractBody()
                        .get("message")).isEqualTo("CAS_ZERO_ROW"));
        assertThat(CALLS.get()).as("4xx 不重试 ⇒ 恰一次").isEqualTo(1);
        assertThat(LAST_TOKEN.get()).as("内部令牌头经真 HTTP 发出").isEqualTo(TOKEN);
    }

    @Test
    @DisplayName("③ 阳性对照：200 契约信封 ⇒ 正常返回 Map（⛔ 不是「一律抛异常」）")
    void realHttp200ReturnsBody() {
        program(200, ENVELOPE_200, "application/json");
        Map<String, Object> body = invoke();
        assertThat(body.get("code")).isEqualTo(0);
        assertThat(CALLS.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("③ 反证：5xx 契约信封 ⇒ 裸 FeignException（保守仍按「响应丢失」）+ 全程只发一次")
    void realHttp5xxIsNotContractRejection() {
        program(500, ENVELOPE_409, "application/json");
        assertThatThrownBy(this::invoke)
                .isInstanceOf(FeignException.class)
                .isNotInstanceOf(PortalOpsClient.ContractRejectionException.class);
        // ⚠️ 归因如实写：本格是「5xx 不被认领」的判据，`0 重试` 只是同场读数 ——
        //    Feign 自带 `ErrorDecoder.Default` 对 5xx 抛 `RetryableException`、而 Feign 10 起
        //    `Feign.Builder` 的缺省 Retryer 本身就是 `NEVER_RETRY` ⇒ **摘掉本仓这枚 Retryer bean
        //    这一格不会红**（MO-M7l 变异实测：3 红全落在装配面/4xx 那三格）。本仓 Retryer 的真判据
        //    是上面 `childContextTakesFeignConfigBeans` 里的 `isSameAs(Retryer.NEVER_RETRY)`。
        assertThat(CALLS.get()).as("同场读数：一次调用只发一次请求").isEqualTo(1);
    }

    @Test
    @DisplayName("③ 反证：4xx 非信封体（反代 HTML 错误页）⇒ 裸 FeignException，⛔ 不冒充契约拒执")
    void realHttp4xxNonEnvelopeIsNotContractRejection() {
        program(409, NON_ENVELOPE_4XX, "text/html");
        assertThatThrownBy(this::invoke)
                .isInstanceOf(FeignException.class)
                .isNotInstanceOf(PortalOpsClient.ContractRejectionException.class);
        assertThat(CALLS.get()).isEqualTo(1);
    }

    private static Response synthetic(int status, String body) {
        feign.Request request = feign.Request.create(feign.Request.HttpMethod.POST,
                "http://mall-portal/internal/ops/reconcile/order-payment",
                Collections.emptyMap(), new byte[0], StandardCharsets.UTF_8);
        return Response.builder()
                .status(status)
                .reason("rejected")
                .request(request)
                .headers(Collections.emptyMap())
                .body(body, StandardCharsets.UTF_8)
                .build();
    }
}
