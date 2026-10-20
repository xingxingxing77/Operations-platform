package com.dev.mall.feign;

import com.dev.mall.common.security.InternalAuthInterceptor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.FeignException;
import feign.Request;
import feign.RequestInterceptor;
import feign.Response;
import feign.Retryer;
import feign.Util;
import feign.codec.ErrorDecoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.io.IOException;
import java.util.Collections;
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
     * 触发 portal 侧受控「按订单归还券」（L1 动作 {@code return_coupon_by_order}，卡 M10 启用段）。
     *
     * <pre>
     * POST /internal/ops/reconcile/return-coupon
     * Headers: X-Mall-Internal-Token; X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
     * body { "order_id":1024, "plan_id":88, "execution_id":45, "plan_version":1, "expect_fence":0 }
     * → 200 envelope {code,message,data:{result:"RECONCILED|NOTHING_TO_RETURN", returned_rows:n, outcome_code:…}}
     * → 409 envelope {code:"EXECUTION_NOT_AUTHORIZED|ACTION_ENDPOINT_MISMATCH", …}
     * </pre>
     *
     * <p>同 {@link #reconcileOrderPayment} 的纪律：执行依据取自授权过程返回的**冻结字段**（`order_id`/`action`），
     * ⛔ 请求体同名字段不得覆盖；内部令牌由内嵌 {@link FeignConfig} 注入。
     * 🟠 偏离：本端点是 **§B2 执行口的扩面**（FROZEN `Plan1/04` 只写了 `order-payment` 一条），按 MO-M10d 已立的
     * 「代码里落 + 记账」形制落地，⛔ 未改 FROZEN 契约文件。
     */
    @RequestMapping(value = "/internal/ops/reconcile/return-coupon", method = RequestMethod.POST)
    Map<String, Object> returnCouponByOrder(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                            @RequestBody Map<String, Object> request);

    /**
     * 触发 portal 侧受控「券配额对账回写」（L2 动作 {@code reconcile_coupon_quota}，MO-WRAP-R1 补的执行口）。
     *
     * <pre>
     * POST /internal/ops/reconcile/coupon-quota
     * Headers: X-Mall-Internal-Token; X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
     * body { "coupon_id":27 }
     * → 200 envelope {code,data:{result:"RECONCILED|ALREADY_CONSISTENT", count_before/after,
     *                          receive_before/after, quota_total_before/after, updated_rows, outcome_code}}
     * → 404 / 409 envelope {code:"COUPON_NOT_FOUND|PRECONDITION_FAILED|CONCURRENT_STATE_CHANGE", …}
     * </pre>
     *
     * <p>🔴 体里**只有 `coupon_id`**：目标值由 portal 事务内按 `receive_count − history_rows` 现算，
     * 网关 ⛔ 代填 `count/receive_count` —— 那等于让调用方决定"写多少"，是账本类动作最要防的越界。
     *
     * <p>🟠 与 {@link #returnCouponByOrder} 同类：本端点是 **§B2 执行口的扩面**（FROZEN `Plan1/04` 只写了
     * `order-payment` 一条），按 MO-M10d 已立的「代码里落 + 记账」形制落地，⛔ 未改 FROZEN 契约文件。
     */
    @RequestMapping(value = "/internal/ops/reconcile/coupon-quota", method = RequestMethod.POST)
    Map<String, Object> couponQuota(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                    @RequestBody Map<String, Object> request);

    /**
     * 触发 portal 侧受控**退款结果对账**（B-4 `reconcile_refund_status` 的执行口，MO-WRAP-W4 方案甲）。
     *
     * <pre>
     * POST /internal/ops/reconcile/refund-status
     * body { "apply_id": 996001 }
     * → 200 envelope {code, data:{result:"RECONCILED|REFUND_FAILED_CONFIRMED|ALREADY_CONSISTENT|UNKNOWN",
     *                             refund_status_before/after, channel_answer, channel, updated_rows, outcome_code}}
     * → 404 / 409 envelope {code:"REFUND_APPLY_NOT_FOUND|REFUND_TRADE_NO_MISSING|REFUND_NOT_PENDING", …}
     * </pre>
     *
     * <p>🔴 权威读数 = 通道查询（按幂等号）；{@code UNKNOWN}（通道说不清）是合法终态 ⇒ 保持 refund_status=0，
     * 网关侧验证器把 0 读作 INCONCLUSIVE（转人工/复查），⛔ 不把「没查到」当「没退成」。
     */
    @RequestMapping(value = "/internal/ops/reconcile/refund-status", method = RequestMethod.POST)
    Map<String, Object> refundStatus(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                     @RequestBody Map<String, Object> request);

    /**
     * 触发 portal 侧受控**已支付订单收口**（MO-M12a-1 写口；M12 跨域工作流 S5 的落点）。
     *
     * <pre>
     * POST /internal/ops/orders/close
     * Headers: X-Mall-Internal-Token; X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
     * body { "order_id":1024, "expect_status":1 }
     * → 200 envelope {code,message,data:{result:"CLOSED|IDEMPOTENT_SKIP", order_id, order_status, changed}}
     * → 404 / 409 envelope {code:"ORDER_NOT_FOUND|PRECONDITION_FAILED|CONCURRENT_STATE_CHANGE", failed:[…]}
     * </pre>
     *
     * <p>🔴 本口**只改订单状态**（`status=4` 已关闭）：⛔ 不释放库存锁、⛔ 不退券、⛔ 不冲正积分 ——
     * 那三件是 M12 的 S2~S4 各自独立动作。`expect_status` 只接受 1（待发货）/ 2（已发货）。
     *
     * <p>🟠 偏离（记账）：本端点不在 FROZEN `Plan1/04` §B2 原有执行口清单里 ⇒ 与 {@link #returnCouponByOrder}
     * 同形「代码里落 + 记账 + 契约升版」（2026-10-19 04 升 v1.21 补动作目录行）。
     */
    @RequestMapping(value = "/internal/ops/orders/close", method = RequestMethod.POST)
    Map<String, Object> closePaidOrder(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                       @RequestBody Map<String, Object> request);

    /**
     * 触发 portal 侧受控**超时关单扫描**（L1 动作 {@code run_timeout_cancel_sweep}，卡 M11 第五件）。
     *
     * <pre>
     * POST /internal/ops/orders/timeout-cancel
     * Headers: X-Mall-Internal-Token; X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
     * body { "batch_limit":50, "plan_id":88, "execution_id":45 }
     * → 200 {code:200, message:"已取消超时订单 N 单", data:N}
     * </pre>
     *
     * <p>🟠 偏离（记账）：本动作是**批量**扫描（无单订单目标），⛔ 不走 `ops_lock_execution_auth` 订单粒度授权锁
     * ——注册表该动作的 {@code lock_rule} 自己写的就是「逐单 oms_order 行 CAS；无跨单长事务」。受控靠
     * {@code /internal/**} 前缀门 + {@code mall.ops.enabled} 门控（MO-M11 工单 11-5 交付时的同形）。
     * 冻结的 {@code batch_limit} 由网关从计划 params 读出下发（`ActionExecutor` ⑨），本口按 1~500 复校。
     *
     * <p>🔴 R4（B-11）：**本口用独立的超时**（方法参数 {@link Request.Options} 覆写客户端默认的 5s/5s）。
     * 它扫的是一批订单，逐单 CAS 的累计时长与批量大小成正比；套 5s 会让"批次没跑完"被误判成响应丢失
     * （⑩b 转 RECOVERING），下一轮恢复扫描**再扫一遍同一批** ⇒ 同一批订单被重复处理。上限 30s 连接 / 120s 读取。
     */
    @RequestMapping(value = "/internal/ops/orders/timeout-cancel", method = RequestMethod.POST)
    Map<String, Object> timeoutCancelSweep(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                           @RequestBody Map<String, Object> request,
                                           Request.Options options);

    /**
     * 触发 portal 侧受控**库存锁定账修复**（L2 动作 {@code reconcile_stock_lock_ledger}，MO-M11-6b / D104-1）。
     *
     * <pre>
     * POST /internal/ops/reconcile/stock-lock-ledger
     * Headers: X-Mall-Internal-Token; X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
     * body { "sku_id":110 }
     * → 200 {code,message,data:{result:"RECONCILED|ALREADY_CONSISTENT", sku_id, lock_stock_before, inflight, updated_rows, outcome_code}}
     * → 409 {code:"EVIDENCE_ROW_PROTECTED|CONCURRENT_STATE_CHANGE|PRECONDITION_FAILED", …}
     * → 404 {code:"SKU_NOT_FOUND", …}
     * </pre>
     *
     * <p>🟠 偏离（记账，同 {@link #timeoutCancelSweep}）：本动作目标是 sku 行不是订单 ⇒ ⛔ 不套订单粒度的
     * {@code ops_lock_execution_auth}；受控靠 {@code /internal/**} 前缀门 + {@code mall.ops.enabled} 门控 +
     * SQL 里的证据行硬拒。目标值 ⛔ 不在请求体里（注册表 {@code params_schema} 只声明 {@code sku_id}）。
     * 🟠 同 {@link #returnCouponByOrder}：本端点是 **§B2 执行口的扩面**，按 MO-M10d「代码里落 + 记账」形制落地。
     */
    @RequestMapping(value = "/internal/ops/reconcile/stock-lock-ledger", method = RequestMethod.POST)
    Map<String, Object> stockLockLedger(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                         @RequestBody Map<String, Object> request);

    /**
     * 逐单库存偏差修复（C-3 / 工单 11-6 写半，MO-M11-6c；{@code reconcile_order_stock_delta}）。
     *
     * <pre>
     * POST /internal/ops/reconcile/order-stock-delta
     * → 200 {code,message,data:{result:"RECONCILED|ALREADY_CONSISTENT|NO_STOCK_ROWS", order_id,
     *        order_status, order_delete_status, updated_rows, rows:[…], outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED|CONCURRENT_STATE_CHANGE", …}
     * → 404 {code:"ORDER_NOT_FOUND"}
     * </pre>
     *
     * <p>🟠 偏离（记账，同 {@link #stockLockLedger}）：受控靠 {@code /internal/**} 前缀门 +
     * {@code mall.ops.enabled} 门控 + 服务层/SQL 证据行硬拒；目标值 ⛔ 不在请求体里
     * （注册表 {@code params_schema} 只声明 {@code order_id}）。
     */
    @RequestMapping(value = "/internal/ops/reconcile/order-stock-delta", method = RequestMethod.POST)
    Map<String, Object> orderStockDelta(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                         @RequestBody Map<String, Object> request);

    /**
     * 收货状态修复（卡 A-4 执行件，{@code reconcile_receive_status}；MO-A4）。
     *
     * <pre>
     * POST /internal/ops/receive-status
     * → 200 {code,message,data:{result:"RECONCILED|ALREADY_CONSISTENT", order_id, status_before,
     *        receive_time, updated_rows, outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED|ORDER_NOT_RECEIVABLE|SOFT_DELETED|CONCURRENT_STATE_CHANGE", …}
     * → 404 {code:"ORDER_NOT_FOUND"}
     * </pre>
     *
     * <p>🟠 偏离（记账，同 {@link #stockLockLedger}）：受控靠 {@code /internal/**} 前缀门 +
     * {@code mall.ops.enabled} 门控；目标值 ⛔ 不在请求体里（注册表 {@code params_schema} 只声明 {@code order_id}）。
     */
    @RequestMapping(value = "/internal/ops/reconcile/receive-status", method = RequestMethod.POST)
    Map<String, Object> receiveStatus(@RequestHeader("X-Mall-Idempotency-Key") String idempotencyKey,
                                       @RequestBody Map<String, Object> request);

    /**
     * portal 以 **4xx 契约信封**明确拒绝时由 {@link FeignConfig#portalOpsErrorDecoder()} 抛出。
     *
     * <p>存在理由（MO-M7h 修 §5-7f-D）：默认 {@code ErrorDecoder} 把 4xx 一律抛成**不带 body** 的裸
     * {@code FeignException}，网关只能把它当「响应丢失」转 {@code RECOVERING}——而 portal 那条 409 是
     * **已经给出明确结论**的拒执。本异常把解出的信封原样带回网关，使「明确拒绝」与「真异常（超时/IO）」
     * 可分辨：前者继续走既有的 {@code body.code} 分支（由验证器按库读数收口），后者才进恢复窗。
     *
     * <p>信封形状与成功响应**同一套**（{@code {code,message,data}}）⇒ 网关侧复用同一段解析，
     * ⛔ 不开第二套错误体形制。
     */
    final class ContractRejectionException extends FeignException {

        private final transient Map<String, Object> contractBody;

        ContractRejectionException(int status, String message, Request request, byte[] content,
                                   Map<String, Object> contractBody) {
            super(status, message, request, content, Collections.emptyMap());
            this.contractBody = contractBody;
        }

        /** 解出的契约信封（与 200 成功体同形）；调用方按 {@code code} 判成败。 */
        public Map<String, Object> contractBody() {
            return contractBody;
        }
    }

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

        /**
         * 把 portal 的 **4xx 契约信封**解成 {@link ContractRejectionException}（详见该类 javadoc）。
         *
         * <p>边界（刻意取窄，理由都写在此处，⛔ 别悄悄放宽）：
         * <ul>
         *   <li><b>只看 4xx</b>：5xx 可能「副作用已提交而响应未回」⇒ 保守交默认解码器，仍按「响应丢失」进恢复窗。</li>
         *   <li><b>只认信封</b>：body 必须能解析成对象且含 {@code code} 键；反代/网关的 HTML 错误页一律不算，交默认解码器。</li>
         *   <li><b>4xx 里不细分</b>：401（内部凭据无效）这类也判「明确拒绝」——因为调用确实没发生，
         *       且网关**不拿状态码下结论**，终态仍由验证器读库得出（见 {@code OpsRepairGateway} ⑩a）。</li>
         * </ul>
         */
        @Bean
        public ErrorDecoder portalOpsErrorDecoder() {
            return (methodKey, response) -> {
                final byte[] content = readBody(response);
                if (response.status() >= 400 && response.status() < 500) {
                    final Map<String, Object> envelope = parseEnvelope(content);
                    if (envelope != null) {
                        return new ContractRejectionException(response.status(),
                                "portal 明确拒绝（HTTP " + response.status() + "）",
                                response.request(), content, envelope);
                    }
                }
                // 非信封 / 5xx：把**已读出的字节**还原进响应再交默认解码器（⛔ 不让 body 被读空）
                return new ErrorDecoder.Default().decode(methodKey, response.toBuilder().body(content).build());
            };
        }

        private static final ObjectMapper JSON = new ObjectMapper();

        private static byte[] readBody(Response response) {
            try {
                return response.body() == null ? new byte[0] : Util.toByteArray(response.body().asInputStream());
            } catch (IOException e) {
                return new byte[0];
            }
        }

        /** 契约信封必须是 JSON 对象且带 {@code code} 键（本仓统一失败体形状）；否则返回 {@code null}。 */
        private static Map<String, Object> parseEnvelope(byte[] content) {
            if (content.length == 0) {
                return null;
            }
            try {
                Map<String, Object> body = JSON.readValue(content, new TypeReference<Map<String, Object>>() {
                });
                return body != null && body.get("code") != null ? body : null;
            } catch (IOException e) {
                return null;
            }
        }
    }
}
