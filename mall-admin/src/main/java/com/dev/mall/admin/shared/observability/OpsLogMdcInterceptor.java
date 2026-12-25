package com.dev.mall.admin.shared.observability;

import com.dev.mall.common.log.OpsLogMdc;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * L1e：给运维读口的日志绑业务键 MDC（order_id / run_id）。
 *
 * <p>2026-10-25 真机读数：ops-logs 索引里 trace_id 已由 micrometer-tracing 自动写入
 * （portal 1227 / admin 54 / 1710 条），但 order_id 全为空串 ⇒ 集中日志按订单查必空。
 * 本拦截器把「这次请求针对哪个对象」从 URL 取出来放进 MDC：
 * <ul>
 *   <li>路径变量：{@code /ops/observability/orders/{orderId}/timeline|traces}、
 *       {@code /ops/diagnoses/{runId}[/agents|/messages|/cancel]}、{@code /ops/diagnosis-tickets/{runId}}；</li>
 *   <li>查询参数：{@code order_id} / {@code run_id}（logs / messages / observations 读口）。</li>
 * </ul>
 * 这是审计语义（"这次查询针对该订单"），与交易路径里"这行业务真属于该订单"同一族；
 * 值原样进 MDC，不做数值化清洗 —— 查询端按 ES keyword 匹配，垃圾值查不中任何行，不需要这里拦。
 *
 * <p>键名与 {@code logback-spring.xml} 的 LogStash pattern、Vector 字段白名单同名（蛇形）；
 * trace_id / span_id 不在这里写（那是请求自身 trace 的键，由 micrometer-tracing 维护）。
 */
public final class OpsLogMdcInterceptor implements HandlerInterceptor {

    private static final String SCOPE_ATTR = OpsLogMdcInterceptor.class.getName() + ".SCOPE";
    private static final Pattern ORDER_PATH = Pattern.compile("^/ops/observability/orders/([^/]+)/(timeline|traces)$");
    private static final Pattern DIAGNOSIS_RUN_PATH = Pattern.compile("^/ops/diagnoses/([^/]+)(?:/.*)?$");
    private static final Pattern DIAGNOSIS_TICKET_PATH = Pattern.compile("^/ops/diagnosis-tickets/([^/]+)$");

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Map<String, String> fields = new LinkedHashMap<>();
        String path = request.getRequestURI().substring(request.getContextPath().length());
        Matcher matcher = ORDER_PATH.matcher(path);
        if (matcher.matches()) {
            fields.put("order_id", matcher.group(1));
        }
        if (!fields.containsKey("order_id")) {
            // 诊断读口按 run 查（GET /ops/diagnoses/{runId}[/agents|/messages|/cancel]、POST /ops/diagnosis-tickets/{runId}）；
            // run 编号进 MDC 后，worker 侧与 admin 侧的日志可在集中日志里按同一 run_id 对齐
            Matcher run = DIAGNOSIS_RUN_PATH.matcher(path);
            if (run.matches()) {
                fields.put("run_id", run.group(1));
            } else {
                Matcher ticket = DIAGNOSIS_TICKET_PATH.matcher(path);
                if (ticket.matches()) {
                    fields.put("run_id", ticket.group(1));
                }
            }
        }
        putIfPresent(fields, "order_id", request.getParameter("order_id"));
        putIfPresent(fields, "run_id", request.getParameter("run_id"));
        request.setAttribute(SCOPE_ATTR, OpsLogMdc.bind(fields));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        Object scope = request.getAttribute(SCOPE_ATTR);
        if (scope instanceof OpsLogMdc.Scope) {
            ((OpsLogMdc.Scope) scope).close();
        }
    }

    private static void putIfPresent(Map<String, String> fields, String key, String value) {
        if (value != null && !value.isEmpty()) {
            fields.put(key, value);
        }
    }
}
