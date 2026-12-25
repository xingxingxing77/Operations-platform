package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairGateway;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.admin.aftersale.service.OmsOrderReturnApplyService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运维修复网关退款执行体 {@code execute_approved_refund} 的结果两分类：
 *
 * <ul>
 *   <li>portal 明确拒绝业务（抛 {@link ApiException}）⇒ 就地返回 409 信封（{@code CANDIDATE_REJECTED}）；</li>
 *   <li>Feign 超时/连接失败/解码失败（任意其他 RuntimeException）⇒ 原样向上抛，由网关转入
 *       {@code RECOVERING}；不得用 {@code catch (Exception)} 把它吞成"业务拒绝"。</li>
 * </ul>
 *
 * <p>为什么直接测执行体而不走 {@code execute()}：该动作当前默认关闭（{@code enabled=false}，
 * 原因 REFUND_CHANNEL_UNVERIFIED）且需审批，走全链只能靠临时改注册表 + 造审批记录，
 * 会把"开关守卫"和"结果分类"两件事混在一起。
 */
class OpsRepairGatewayRefundExecutorTest {

    /** 用动态代理只实现执行体用到的那一个方法 refund（接口其余方法被调到即抛异常，避免无关签名干扰）。 */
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

    /** portal 回业务拒绝信封（抛 ApiException）：转为 409 信封，不向上抛。 */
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
     * 核心契约：超时/IO/解码失败必须原样上抛（网关据此转入 RECOVERING）。
     * 若把执行体的捕获范围改回 {@code Exception}，本用例即失败（异常被吞、变成返回值而不是抛出）。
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

    /** 缺 apply_id：返回 409 且不调 portal（参数不全是入参问题，不该把请求发出去）。 */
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
