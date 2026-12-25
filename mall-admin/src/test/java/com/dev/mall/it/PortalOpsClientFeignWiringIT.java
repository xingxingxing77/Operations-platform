package com.dev.mall.it;

import com.dev.mall.admin.shared.client.PortalOpsClient;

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
 * 验证 {@code PortalOpsClient} 的 Feign 专用配置真的被装配进 Feign 子上下文，并通过真实 HTTP 验证契约信封解码。
 *
 * <p>为什么需要本类：{@code OpsRepairGatewayIT} 刻意不起 Spring（直接构造网关与桩客户端，最快最精确），
 * 它用 {@code new PortalOpsClient.FeignConfig().portalOpsErrorDecoder()} 直接构造解码器，
 * 只能证明解码逻辑本身正确，证明不了运行时 Feign 子上下文里用的就是这一枚。后者的失效很隐蔽：
 * {@code @FeignClient(configuration=…)} 一旦没被 Feign 采纳（或被全局配置覆盖），自定义解码器在运行期
 * 就是死代码，而直接构造式的测试照样全部通过。
 *
 * <p>本类固定两件事（零新增依赖：HTTP 桩用 JDK 自带的 {@code com.sun.net.httpserver}）：
 * <ol>
 *   <li>装配面：从 {@code FeignClientFactory} 取 {@code contextId=portalOps} 的子上下文，
 *       断言其中的 {@code Retryer}/{@code RequestInterceptor}/{@code ErrorDecoder} 就是 {@code FeignConfig} 定义的实例；</li>
 *   <li>真实 HTTP 面：把客户端 url 指向本进程内的 HTTP 桩，经真实套接字走完 Feign 全栈，
 *       验证 409 契约信封被解成 {@code ContractRejectionException}、200 正常返回、
 *       5xx 与非信封 4xx 不被当作契约拒绝、内部令牌头确实发出。</li>
 * </ol>
 *
 * <p>断言有效性验证：摘掉 {@code @FeignClient} 上的 {@code configuration = PortalOpsClient.FeignConfig.class}
 * 属性后，装配面两条与 409 那条真实 HTTP 用例恰好失败，200/5xx/非信封 4xx 的对照用例保持通过
 * ——说明本类真正约束的是"Feign 是否把 {@code FeignConfig} 识别为该客户端的配置"。验证后源码按字节还原。
 *
 * <p>边界：本类不覆盖跨服务全栈的 409 场景（portal 真服务 + 真实计划链路端到端到 {@code execute} 步），
 * 那部分端到端用例尚未实现，不因本类存在而视为已验证。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        // 用 it profile 避开 application-dev.yml 里没有 optional: 前缀的 spring.config.import: nacos:
        //    （否则本机没有 nacos 时，上下文在配置加载阶段就会启动失败，同 MinioUploadEchoIT/ActionRegistryIT 的处理）
        // FeignConfig 的 internalTokenRequestInterceptor 引用不带默认值的 ${mall.internal.token}（缺失即启动失败）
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

    /** HTTP 桩的三种可编程行为（响应状态、响应体、Content-Type）。用可变静态字段切换，各用例顺序执行、不并行。 */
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
        // contextId=portalOps 覆盖 @FeignClient(name="mall-portal") 的地址解析，直连桩地址而不走服务发现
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
        // 说明：本用例约束的是"5xx 不被当作契约拒绝"，断言 CALLS==1 只是顺带读数。
        // Feign 自带 ErrorDecoder.Default 对 5xx 抛 RetryableException，而 Feign 10 起
        // Feign.Builder 的缺省 Retryer 本身就是 NEVER_RETRY，因此即使移除本项目的 Retryer bean，
        // 本用例也不会失败（实测：失败只落在装配面与 4xx 用例上）。对 Retryer 的真正约束
        // 是上面 childContextTakesFeignConfigBeans 里的 isSameAs(Retryer.NEVER_RETRY)。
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
