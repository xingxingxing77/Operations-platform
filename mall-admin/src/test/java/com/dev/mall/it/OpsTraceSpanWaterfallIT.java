package com.dev.mall.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * trace span 瀑布口的端到端（P5-2）：真夹具库 + 真路由 + 登录态。
 *
 * <p>验证三件事：① 派生行按 span_index 纵序返回、耗时在 Java 侧算秒（1.000/NULL 不编 0）、
 * 状态计数汇总在场；② 无派生行的 trace 返回 404 TRACE_NOT_FOUND（不是空列表假装查到）；
 * ③ kind 越界 400 SPAN_KIND_INVALID。
 *
 * <p>夹具用 996_7xx 号段 trace_id（9967xx 字符串），与订单 IT 的 995_8xx / 996_9xx 数字段不撞；
 * 用完删净。{@code mall.ops.enabled=true} 打开观测路由（口径同 /ops/observability 全族）。
 */
@Tag("integration")
@ActiveProfiles("it")
@Import(AdminItAuthSeam.class)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.ops.repair.precheck-secret=it-p52-waterfall-precheck-placeholder-not-a-secret",
        "mall.internal.token=it-p52-waterfall-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@DisplayName("P5-2 GET /ops/observability/trace-spans/{kind}/{id}/waterfall（纵序/耗时/404/400）")
class OpsTraceSpanWaterfallIT {

    private static final String PATH = "/ops/observability/trace-spans";
    private static final String TEST_ONLY_JWT_SECRET = "it-p52-waterfall-" + UUID.randomUUID();

    private static final String TRACE_ID = "IT-P52-WATERFALL-001";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM ops_trace_span WHERE trace_id = ?", TRACE_ID);
    }

    private void seedSpans() {
        jdbc.update("INSERT INTO ops_trace_span (trace_kind, trace_id, span_name, parent_span_id, span_index,"
                        + " start_time, end_time, status, source_ref, derived_at)"
                        + " VALUES ('ORDER', ?, 'create', NULL, 0, '2026-11-23 10:00:00', '2026-11-23 10:00:01',"
                        + " 'OK', 'oms_order:996701', NOW())", TRACE_ID);
        jdbc.update("INSERT INTO ops_trace_span (trace_kind, trace_id, span_name, parent_span_id, span_index,"
                        + " start_time, end_time, status, source_ref, derived_at)"
                        + " VALUES ('ORDER', ?, 'pay', NULL, 1, '2026-11-23 10:01:00', NULL,"
                        + " 'PENDING', 'oms_order:996701', NOW())", TRACE_ID);
    }

    @Test
    @DisplayName("① 纵序 + 耗时秒算（1.000 / PENDING 的 null）+ 状态计数汇总")
    void waterfallReturnsOrderedSpansWithComputedDurations() throws Exception {
        seedSpans();

        mockMvc.perform(get(PATH + "/ORDER/{traceId}/waterfall", TRACE_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.trace_kind").value("ORDER"))
                .andExpect(jsonPath("$.data.spans.length()").value(2))
                .andExpect(jsonPath("$.data.spans[0].span_name").value("create"))
                .andExpect(jsonPath("$.data.spans[0].duration_seconds").value(1.0))
                .andExpect(jsonPath("$.data.spans[1].span_name").value("pay"))
                .andExpect(jsonPath("$.data.spans[1].duration_seconds").doesNotExist())
                .andExpect(jsonPath("$.data.spans[1].status").value("PENDING"))
                .andExpect(jsonPath("$.data.status_summary.OK").value(1))
                .andExpect(jsonPath("$.data.status_summary.PENDING").value(1));
    }

    @Test
    @DisplayName("② 无派生行的 trace ⇒ 404 TRACE_NOT_FOUND（不是空列表假装查到）")
    void unknownTraceIs404NotAnEmptyList() throws Exception {
        mockMvc.perform(get(PATH + "/ORDER/{traceId}/waterfall", "IT-P52-ABSENT"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("TRACE_NOT_FOUND")));
    }

    @Test
    @DisplayName("③ kind 越界（不在三枚举白名单）⇒ 400 SPAN_KIND_INVALID")
    void unknownKindIs400() throws Exception {
        mockMvc.perform(get(PATH + "/ZIPKIN/{traceId}/waterfall", TRACE_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("SPAN_KIND_INVALID")));
    }
}
