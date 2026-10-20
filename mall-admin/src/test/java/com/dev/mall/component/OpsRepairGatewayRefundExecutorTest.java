package com.dev.mall.component;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.dto.PortalRefundResult;
import com.dev.mall.service.OmsOrderReturnApplyService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R0-B01 判据：`execute_approved_refund` 执行体的**两分类**。
 *
 * <ul>
 *   <li>portal **明确拒绝**（{@link ApiException}）⇒ 就地 409 信封（{@code CANDIDATE_REJECTED}）；</li>
 *   <li>Feign 超时/连接失败/解码失败（任意其他 RuntimeException）⇒ **向上抛**，由网关 ⑩b 转
 *       {@code RECOVERING}；⛔ 不得被吞成"业务拒绝"（旧形状 = {@code catch (Exception)}）。</li>
 * </ul>
 *
 * <p>为什么直接钉执行体而不是走 {@code execute()}：该动作现为 `enabled=false`（REFUND_CHANNEL_UNVERIFIED）
 * 且需审批，走全链只能靠临时改注册表 + 造审批链，判据会把"守卫"和"分类"两件事混在一起。
 */
class OpsRepairGatewayRefundExecutorTest {

    /** 只实现本执行体用到的那一个方法（接口还有四枚别的方法 ⇒ 用代理，不被无关签名拖累）。 */
    private static OmsOrderReturnApplyService refundService(AtomicInteger calls, PortalRefundResult result,
                                                             RuntimeException boom) {
        return (OmsOrderReturnApplyService) java.lang.reflect.Proxy.newProxyInstance(
                OmsOrderReturnApplyService.class.getClassLoader(),
                new Class<?>[]{OmsOrderReturnApplyService.class},
                (proxy, method, args) -> {
                    if (!"refund".equals(method.getName())) {
                        throw new UnsupportedOperationException("本判据只触发 refund：" + method.getName());
                    }
                    calls.incrementAndGet();
                    if (boom != null) {
                        throw boom;
                    }
                    return result;
                });
    }

    private static Map<String, Object> planWithApplyId(String raw) {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("apply_id_raw", raw);
        return plan;
    }

    @Test
    void successReturnsReconciledEnvelope() {
        AtomicInteger calls = new AtomicInteger();
        PortalRefundResult r = new PortalRefundResult();
        r.setRefundStatus(1);
        r.setRefundTradeNo("RF-1");

        Map<String, Object> env = OpsRepairGateway.executeApprovedRefund(
                refundService(calls, r, null), 7L, planWithApplyId("42"));

        assertEquals(1, calls.get());
        assertEquals(200L, env.get("code"));
        assertEquals("RECONCILED", env.get("outcome_code"));
        assertTrue(String.valueOf(env.get("message")).contains("RF-1"));
    }

    @Test
    void nonSuccessStatusIsNotEffectiveButNotException() {
        AtomicInteger calls = new AtomicInteger();
        PortalRefundResult r = new PortalRefundResult();
        r.setRefundStatus(0);

        Map<String, Object> env = OpsRepairGateway.executeApprovedRefund(
                refundService(calls, r, null), 7L, planWithApplyId("42"));

        assertEquals(1, calls.get());
        assertEquals(200L, env.get("code"));
        assertEquals("NOT_EFFECTIVE", env.get("outcome_code"));
    }

    /** 明确拒绝：portal 回业务门信封 ⇒ 409 信封（不抛）。 */
    @Test
    void apiExceptionIsExplicitRejection() {
        AtomicInteger calls = new AtomicInteger();

        Map<String, Object> env = OpsRepairGateway.executeApprovedRefund(
                refundService(calls, null, new ApiException("申请单状态不允许退款")), 7L, planWithApplyId("42"));

        assertEquals(1, calls.get());
        assertEquals(409L, env.get("code"));
        assertEquals("CANDIDATE_REJECTED", env.get("outcome_code"));
        assertTrue(String.valueOf(env.get("message")).contains("明确拒绝"));
    }

    /**
     * 🔴 B-01 的核心：超时/IO/解码失败**必须上抛**（⇒ 网关 ⑩b 转 RECOVERING）。
     * 变异刀：把 catch 改回 {@code Exception} ⇒ 本格恰红（返回值而不是抛）。
     */
    @Test
    void responseLossIsRethrownNotSwallowed() {
        AtomicInteger calls = new AtomicInteger();
        RuntimeException timeout = new RuntimeException("Read timed out");

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
                OpsRepairGateway.executeApprovedRefund(
                        refundService(calls, null, timeout), 7L, planWithApplyId("42")));

        assertEquals(1, calls.get());
        assertEquals("Read timed out", thrown.getMessage());
    }

    /** 缺 apply_id ⇒ 409 且**不调** portal（参数不全不是"业务拒绝"，更不该发请求）。 */
    @Test
    void missingApplyIdRejectedBeforeCallingPortal() {
        AtomicInteger calls = new AtomicInteger();

        Map<String, Object> env = OpsRepairGateway.executeApprovedRefund(
                refundService(calls, null, new RuntimeException("不该被调用")), 7L, planWithApplyId(null));

        assertEquals(0, calls.get());
        assertEquals(409L, env.get("code"));
        assertEquals("CANDIDATE_REJECTED", env.get("outcome_code"));
        assertTrue(String.valueOf(env.get("message")).contains("缺 apply_id"));
    }
}
