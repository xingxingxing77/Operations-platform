package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 按服务最近样本链路摘要的纯函数（Z-P4）：
 * <ol>
 *   <li>只保留包含目标服务 span 的 trace；入口操作取根 span，时间取最早 span 起点、耗时取最晚 end − 最早 start；</li>
 *   <li>是否出错沿用 T-P1 判定（error=true / http.status_code>=500 / status.code=ERROR）；</li>
 *   <li>最近优先：按 start_at 降序、同起点按 trace_id 升序；起点缺失排最后；limit 截取；</li>
 *   <li>重复 trace/span 去重；入口操作去掉 URL 查询串并限长；输出不含 tags。</li>
 * </ol>
 *
 * <p>本类不启动容器、不连库、不连 Zipkin。
 */
@DisplayName("Z-P4 按服务最近样本链路摘要")
class ServiceTraceSummarizerTest {

    private static TraceStore.SpanView span(String id, String parentId, String service, String operation,
                                           String startAt, long durationUs, Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, operation, startAt, durationUs, "SERVER", tags);
    }

    private static TraceWindowStore.WindowTrace trace(String traceId, TraceStore.SpanView... spans) {
        return new TraceWindowStore.WindowTrace(traceId, List.of(spans));
    }

    @Test
    @DisplayName("摘要字段、入口操作、整条链路起止与错误标记；不含目标服务的 trace 被排除")
    void summarizesTracesWithEntryOperationDurationAndErrorFlag() {
        TraceWindowStore.WindowTrace older = trace("trace-old",
                span("gw-old", null, "mall-gateway", "GET /order/list",
                        "2026-12-20T10:00:00Z", 100_000L, Map.of()),
                span("po-old", "gw-old", "mall-portal", "SELECT trade_order",
                        "2026-12-20T10:00:00.010Z", 20_000L, Map.of()));
        TraceWindowStore.WindowTrace newer = trace("trace-new",
                span("gw-new", null, "mall-gateway", "POST /order/create",
                        "2026-12-20T11:00:00Z", 200_000L, Map.of("error", "true")),
                span("po-new", "gw-new", "mall-portal", "INSERT trade_order",
                        "2026-12-20T11:00:00.050Z", 300_000L, Map.of()));
        TraceWindowStore.WindowTrace otherService = trace("trace-other",
                span("po-only", null, "mall-portal", "GET /home", "2026-12-20T12:00:00Z", 1_000L, Map.of()));

        ServiceTraceSummarizer.Result result = ServiceTraceSummarizer.summarize(
                List.of(older, newer, otherService), "mall-gateway", 10);

        assertThat(result.traces_scanned()).isEqualTo(2);
        assertThat(result.services_seen()).containsExactly("mall-gateway", "mall-portal");
        assertThat(result.traces()).hasSize(2);

        ServiceTraceSummarizer.TraceSummary newest = result.traces().get(0);
        assertThat(newest.trace_id()).isEqualTo("trace-new");
        assertThat(newest.entry_operation()).isEqualTo("POST /order/create");
        assertThat(newest.start_at()).isEqualTo("2026-12-20T11:00:00Z");
        assertThat(newest.duration_us()).isEqualTo(350_000L);
        assertThat(newest.error()).isTrue();
        assertThat(newest.span_count()).isEqualTo(2);

        ServiceTraceSummarizer.TraceSummary second = result.traces().get(1);
        assertThat(second.trace_id()).isEqualTo("trace-old");
        assertThat(second.entry_operation()).isEqualTo("GET /order/list");
        assertThat(second.start_at()).isEqualTo("2026-12-20T10:00:00Z");
        assertThat(second.duration_us()).isEqualTo(100_000L);
        assertThat(second.error()).isFalse();
        assertThat(second.span_count()).isEqualTo(2);
    }

    @Test
    @DisplayName("入口操作取根 span（即使子 span 更早）；多个根按起点再按 spanId 确定性排序")
    void entryOperationComesFromRootSpanDeterministically() {
        TraceWindowStore.WindowTrace trace = trace("trace-roots",
                span("a-root", null, "mall-gateway", "POST /root-a",
                        "2026-12-20T12:00:00Z", 50_000L, Map.of()),
                span("b-root", null, "mall-gateway", "GET /root-b",
                        "2026-12-20T12:00:00Z", 80_000L, Map.of()),
                span("child", "a-root", "mall-portal", "GET /child",
                        "2026-12-20T11:59:59.900Z", 500_000L, Map.of()));

        ServiceTraceSummarizer.Result result = ServiceTraceSummarizer.summarize(
                List.of(trace), "mall-gateway", 10);

        ServiceTraceSummarizer.TraceSummary summary = result.traces().get(0);
        assertThat(summary.entry_operation()).isEqualTo("POST /root-a");
        assertThat(summary.start_at()).isEqualTo("2026-12-20T11:59:59.900Z");
        assertThat(summary.duration_us()).isEqualTo(500_000L);
    }

    @Test
    @DisplayName("最近优先：同起点按 traceId 升序，起点缺失排最后；limit 在排序后截取")
    void ordersNewestFirstAndAppliesLimitAfterSorting() {
        TraceWindowStore.WindowTrace tA = trace("trace-a",
                span("a", null, "mall-gateway", "op-a", "2026-12-20T12:00:00Z", 10_000L, Map.of()));
        TraceWindowStore.WindowTrace tB = trace("trace-b",
                span("b", null, "mall-gateway", "op-b", "2026-12-20T12:00:00Z", 10_000L, Map.of()));
        TraceWindowStore.WindowTrace tC = trace("trace-c",
                span("c", null, "mall-gateway", "op-c", "2026-12-20T12:00:00Z", 10_000L, Map.of()));
        TraceWindowStore.WindowTrace tNull = trace("trace-null",
                span("n", null, "mall-gateway", "op-null", null, 10_000L, Map.of()));

        ServiceTraceSummarizer.Result all = ServiceTraceSummarizer.summarize(
                List.of(tNull, tC, tB, tA), "mall-gateway", 10);
        assertThat(all.traces()).extracting(ServiceTraceSummarizer.TraceSummary::trace_id)
                .containsExactly("trace-a", "trace-b", "trace-c", "trace-null");
        assertThat(all.traces().get(3).start_at()).isNull();
        assertThat(all.traces().get(3).duration_us()).isNull();
        assertThat(all.traces().get(3).entry_operation()).isEqualTo("op-null");

        ServiceTraceSummarizer.Result limited = ServiceTraceSummarizer.summarize(
                List.of(tNull, tC, tB, tA), "mall-gateway", 2);
        assertThat(limited.traces()).extracting(ServiceTraceSummarizer.TraceSummary::trace_id)
                .containsExactly("trace-a", "trace-b");
        assertThat(limited.traces_scanned()).isEqualTo(4);
    }

    @Test
    @DisplayName("错误判定沿用 T-P1 三种命中方式；只有子 span 出错也把整条链路标为出错")
    void detectsErrorFromAnySpan() {
        TraceWindowStore.WindowTrace httpError = trace("trace-http",
                span("h-root", null, "mall-gateway", "GET /order/detail", "2026-12-20T12:00:00Z", 10_000L, Map.of()),
                span("h-child", "h-root", "mall-portal", "GET /order/detail",
                        "2026-12-20T12:00:00.001Z", 10_000L, Map.of("http.status_code", "503")));
        TraceWindowStore.WindowTrace statusError = trace("trace-status",
                span("s-root", null, "mall-gateway", "GET /order/detail", "2026-12-20T12:01:00Z", 10_000L,
                        Map.of("status.code", "ERROR")));
        TraceWindowStore.WindowTrace okTrace = trace("trace-ok",
                span("o-root", null, "mall-gateway", "GET /order/detail", "2026-12-20T12:02:00Z", 10_000L,
                        Map.of("http.status_code", "200", "error", "false")));

        ServiceTraceSummarizer.Result result = ServiceTraceSummarizer.summarize(
                List.of(httpError, statusError, okTrace), "mall-gateway", 10);

        assertThat(result.traces()).extracting(ServiceTraceSummarizer.TraceSummary::trace_id)
                .containsExactly("trace-ok", "trace-status", "trace-http");
        assertThat(result.traces().get(0).error()).isFalse();
        assertThat(result.traces().get(1).error()).isTrue();
        assertThat(result.traces().get(2).error()).isTrue();
    }

    @Test
    @DisplayName("重复 trace 与重复 span 去重；入口操作去掉查询串并限长；空输入返回空结果")
    void dedupesAndSanitizesEntryOperation() {
        String longOp = "GET /order/detail/" + "x".repeat(300);
        TraceWindowStore.WindowTrace t1 = trace("trace-dup",
                span("root", null, "mall-gateway", "GET /order/detail?access_token=SENTINEL#frag",
                        "2026-12-20T12:00:00Z", 10_000L, Map.of()),
                span("child", "root", "mall-portal", "SELECT order", "2026-12-20T12:00:00.005Z", 5_000L, Map.of()));
        TraceWindowStore.WindowTrace t1Dup = trace("trace-dup",
                span("root", null, "mall-gateway", "GET /order/detail?access_token=SENTINEL#frag",
                        "2026-12-20T12:00:00Z", 10_000L, Map.of()),
                span("child", "root", "mall-portal", "SELECT order", "2026-12-20T12:00:00.005Z", 5_000L, Map.of()),
                span("child2", "root", "mall-portal", "SELECT order item", "2026-12-20T12:00:00.006Z", 2_000L, Map.of()));

        ServiceTraceSummarizer.Result result = ServiceTraceSummarizer.summarize(
                List.of(t1, t1Dup), "mall-gateway", 10);

        assertThat(result.traces_scanned()).isEqualTo(1);
        assertThat(result.traces()).hasSize(1);
        ServiceTraceSummarizer.TraceSummary summary = result.traces().get(0);
        assertThat(summary.entry_operation()).isEqualTo("GET /order/detail");
        assertThat(summary.span_count()).isEqualTo(3);

        ServiceTraceSummarizer.Result longOpResult = ServiceTraceSummarizer.summarize(
                List.of(trace("trace-long", span("l", null, "mall-gateway", longOp,
                        "2026-12-20T12:00:00Z", 1_000L, Map.of()))), "mall-gateway", 10);
        String entry = longOpResult.traces().get(0).entry_operation();
        assertThat(entry).hasSize(257).endsWith("…");
        assertThat(entry).doesNotContain("SENTINEL");

        ServiceTraceSummarizer.Result empty = ServiceTraceSummarizer.summarize(List.of(), "mall-gateway", 10);
        assertThat(empty.traces()).isEmpty();
        assertThat(empty.traces_scanned()).isZero();
        assertThat(empty.services_seen()).isEmpty();
    }
}
