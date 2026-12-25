package com.dev.mall.admin.shared.observability;

import com.dev.mall.admin.shared.observability.OpsLogMdcInterceptor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1e 观测读口的 MDC 拦截器：preHandle 时「这次请求针对哪个对象」进 MDC，
 * afterCompletion 恢复 —— 控制器、LogStore、WebLogAspect 的当条日志由此带上 order_id/run_id。
 * 2026-10-25 真机读数：拦截器之前 ops-logs 索引 order_id 全空串（1710 条里 0 条非空）。
 */
@DisplayName("L1e 观测读口 MDC 拦截器")
class OpsLogMdcInterceptorTest {

    private final OpsLogMdcInterceptor interceptor = new OpsLogMdcInterceptor();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @AfterEach
    void cleanMdc() {
        MDC.clear();
    }

    @Test
    void orderPathVariableBindsOrderIdAndAfterCompletionRestores() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops/observability/orders/285/traces");
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(MDC.get("order_id")).isEqualTo("285");

        interceptor.afterCompletion(request, response, new Object(), null);
        assertThat(MDC.get("order_id")).isNull();
    }

    @Test
    void timelinePathBindsTooAndExistingMdcValueIsRestored() {
        MDC.put("order_id", "9000025");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops/observability/orders/285/timeline");
        interceptor.preHandle(request, response, new Object());
        assertThat(MDC.get("order_id")).isEqualTo("285");

        interceptor.afterCompletion(request, response, new Object(), null);
        // 恢复为进入前的值，而不是盲删（调用线程可能带着自己的 MDC）
        assertThat(MDC.get("order_id")).isEqualTo("9000025");
    }

    @Test
    void queryParamsBindOrderIdAndRunId() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops/observability/logs");
        request.setQueryString("order_id=9000025&run_id=60&trace_id=ignored");
        request.addParameter("order_id", "9000025");
        request.addParameter("run_id", "60");
        request.addParameter("trace_id", "6add75b4");
        interceptor.preHandle(request, response, new Object());

        assertThat(MDC.get("order_id")).isEqualTo("9000025");
        assertThat(MDC.get("run_id")).isEqualTo("60");
        // trace_id 是请求自身 trace 的键（micrometer-tracing 维护），本拦截器不写
        assertThat(MDC.get("trace_id")).isNull();

        interceptor.afterCompletion(request, response, new Object(), null);
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("run_id")).isNull();
    }

    @Test
    void noIdentifierMeansNoBindingButStillSucceeds() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops/observability/logs");
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("run_id")).isNull();

        // 没绑任何键也要能安全收尾（scope 为空集合的 no-op）
        interceptor.afterCompletion(request, response, new Object(), null);
    }

    @Test
    void nonObservabilityPathLeavesMdcUntouched() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops/diagnoses/60");
        // 挂载面扩到诊断读口后，这条路径现在会绑 run_id —— 见下面 runIdPathsBind 一格
        interceptor.preHandle(request, response, new Object());
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("run_id")).isEqualTo("60");
        interceptor.afterCompletion(request, response, new Object(), null);
        assertThat(MDC.get("run_id")).isNull();
    }

    @Test
    void runIdPathsBindRunId() {
        for (String path : new String[]{"/ops/diagnoses/60", "/ops/diagnoses/60/agents",
                "/ops/diagnoses/60/messages", "/ops/diagnosis-tickets/60"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            interceptor.preHandle(request, response, new Object());
            assertThat(MDC.get("run_id")).as(path).isEqualTo("60");
            assertThat(MDC.get("order_id")).as(path).isNull();
            interceptor.afterCompletion(request, response, new Object(), null);
            assertThat(MDC.get("run_id")).as(path + " 收尾后恢复").isNull();
        }
    }

    @Test
    void trulyUnrelatedPathLeavesMdcUntouched() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/product/list");
        interceptor.preHandle(request, response, new Object());
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("run_id")).isNull();
        interceptor.afterCompletion(request, response, new Object(), null);
    }

    @Test
    void afterCompletionWithoutPreHandleIsSafe() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops/observability/logs");
        // 容器异常路径可能跳过 preHandle；不抛即过
        interceptor.afterCompletion(request, response, new Object(), null);
    }
}
