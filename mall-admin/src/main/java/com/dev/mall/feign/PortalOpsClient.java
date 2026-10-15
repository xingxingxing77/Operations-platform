package com.dev.mall.feign;

import com.dev.mall.common.security.InternalAuthInterceptor;

import feign.Request;
import feign.RequestInterceptor;
import feign.Retryer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * MallOps 受控修复执行的 Feign 客户端（M7，04 §B2 逐字）：mall-admin 网关 → mall-portal 内部执行口。
 *
 * <pre>
 * POST /internal/ops/reconcile/order-payment
 * Header: X-Mall-Internal-Token（由本件内嵌 FeignConfig 注入）
 *         X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
 * body { "order_id":…, "expect_amount":"…", "plan_id":…, "execution_id":… }
 * → 200 envelope {code,message,data:{result/order_status/payment_time/stock_deducted/outcome_code}}
 * → 409 envelope {code:"PRECONDITION_FAILED|CONCURRENT_STATE_CHANGE|EXECUTION_NOT_AUTHORIZED", …}
 * </pre>
 *
 * <p>🔴 本仓统一失败体是 {@code HTTP 200 + body code:500} 与 409 契约体 ⇒ 调用方必须<a>读 body 的 code</a>
 * 而不是只看 HTTP 状态码（与 {@link PortalRefundClient} 同纪律）。
 *
 * <p>🔴 **0 重试 + 5s 超时**（卡 M7 定稿；理由见 02 §3.4 v1.4 P0-3：HTTP 超时/Feign 失败 <b>≠</b> 业务失败，
 * 由网关转复查，&#x26D4; 让 Feign 自动重试制造第二次副作用）。重试/超时都收在<b>内嵌</b>
 * {@link FeignConfig} 里——它只服务本客户端，不污染全局 Feign 配置（形制与理由同 {@code PortalRefundFeignConfig}）。
 *
 * <p>⚠️ Feign 经服务发现<b>直连提供者、不过网关</b> ⇒ 必带 {@code X-Mall-Internal-Token}；凭据值用不带默认值的
 * {@code ${mall.internal.token}}（解析不到即启动失败，&#x26D4; 悄悄不带凭据）。
 *
 * <p>🔴 {@code contextId} 必需：本仓已有三个也叫 {@code mall-portal} 的 {@code @FeignClient}
 * （{@code PortalRefundClient} / {@code PortalCommentAiClient} / {@code PortalAiTicketClient}），
 * 不区分 contextId 会撞 {@code FeignClientSpecification} 的 bean 名 ⇒ admin 上下文启动即失败
 * （MO-M7b-2b 跑既有 {@code ActionRegistryIT} 现证 {@code BeanDefinitionOverrideException}）。
 */
@FeignClient(name = "mall-portal", contextId = "portalOps", configuration = PortalOpsClient.FeignConfig.class)
public interface PortalOpsClient {

    /**
     * 触发 portal 侧受控支付修复。
     *
     * @param idempotencyKey 幂等键 {@code {plan_id}:{action}:{attempt}}（服务端生成，⛔ 客户端不可改号绕过防重）
     * @param request        入口身份线索（order_id/expect_amount/plan_id/execution_id；真执行依据取自授权过程冻结字段）
     * @return 契约信封 {@code {code,message,data}}；成败一律读 {@code code}
     */
    @RequestMapping(value = "/internal/ops/reconcile/order-payment", method = RequestMethod.POST)
    Map<String, Object> reconcileOrderPayment(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                              @RequestBody Map<String, Object> request);

    /**
     * 只服务 {@link PortalOpsClient} 的 Feign 子上下文配置。
     *
     * <p>刻意<b>没有</b> {@code @Configuration}/{@code @Component}：由 {@code @FeignClient(configuration=…)} 指给 Feign，
     * Feign 为每个客户端单独建子上下文 ⇒ 本配置不外溢到 mall-admin 自己的请求链。
     */
    class FeignConfig {

        /** 注入内部令牌头（机制与理由见 {@link PortalRefundClient}）。 */
        @Bean
        public RequestInterceptor internalTokenRequestInterceptor(
                @Value("${mall.internal.token}") String internalToken) {
            return template -> template.header(InternalAuthInterceptor.HEADER, internalToken);
        }

        /** 0 重试：业务失败/超时都交给网关转复查，⛔ 由 Feign 自动重试制造第二副作用。 */
        @Bean
        public Retryer feignRetryer() {
            return Retryer.NEVER_RETRY;
        }

        /** 5s 连接 / 5s 读超时（⛔ 不持 admin 执行行锁等外部调用，见 02 §3.4 v1.8）。 */
        @Bean
        public Request.Options feignOptions() {
            return new Request.Options(5, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, true);
        }
    }
}
