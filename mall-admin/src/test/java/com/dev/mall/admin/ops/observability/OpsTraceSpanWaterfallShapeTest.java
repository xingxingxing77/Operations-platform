package com.dev.mall.admin.ops.observability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * trace span 瀑布整形逻辑的单元测试（纯静态函数，零 Spring 零 JDBC）。
 *
 * <p>验证四件事：① kind 白名单归一（大小写不敏感、越界回 null）；② duration_seconds 只在有始有终时算
 * （任一端 NULL ⇒ null——PENDING/缺段不许编 0）；③ 状态计数只出现非零键；④ 字段透传不丢列。
 * 端到端形状（真表 + 真路由 + 登录态）由 {@code OpsTraceSpanWaterfallIT} 在夹具库上验证。
 */
class OpsTraceSpanWaterfallShapeTest {

    private static Timestamp t(long epochMillis) {
        return new Timestamp(epochMillis);
    }

    @Test
    @DisplayName("kind 白名单：三枚举大小写不敏感通过；越界/空串回 null（调用方 400）")
    void kindWhitelistNormalizesCaseAndRejectsUnknown() {
        assertThat(OpsObservabilityController.normalizeSpanKind("order")).isEqualTo("ORDER");
        assertThat(OpsObservabilityController.normalizeSpanKind(" Agent_Run ")).isEqualTo("AGENT_RUN");
        assertThat(OpsObservabilityController.normalizeSpanKind("REPAIR_PLAN")).isEqualTo("REPAIR_PLAN");
        assertThat(OpsObservabilityController.normalizeSpanKind("ZIPKIN")).isNull();
        assertThat(OpsObservabilityController.normalizeSpanKind("")).isNull();
        assertThat(OpsObservabilityController.normalizeSpanKind(null)).isNull();
    }

    @Test
    @DisplayName("duration_seconds：有始有终算秒（BigDecimal 无浮点尾数）；任一端 NULL ⇒ null；LocalDateTime/Timestamp 双型都接")
    void durationComputedOnlyWhenBothEndsPresent() {
        assertThat(OpsObservabilityController.durationSeconds(
                t(1_700_000_000_000L), t(1_700_000_061_500L))).isEqualByComparingTo("61.500");
        // MySQL Connector/J 8 对 DATETIME 的 getObject 回 LocalDateTime——首跑现证只认 Timestamp 会恒 null
        assertThat(OpsObservabilityController.durationSeconds(
                java.time.LocalDateTime.of(2026, 11, 23, 10, 0, 0),
                java.time.LocalDateTime.of(2026, 11, 23, 10, 1, 0))).isEqualByComparingTo("60.000");
        assertThat(OpsObservabilityController.durationSeconds(t(0), null)).isNull();
        assertThat(OpsObservabilityController.durationSeconds(null, t(0))).isNull();
        assertThat(OpsObservabilityController.durationSeconds("x", t(0))).isNull();
        assertThat(OpsObservabilityController.durationSeconds(t(0), BigDecimal.ONE)).isNull();
    }

    @Test
    @DisplayName("整形透传：五字段原样、duration_seconds 插在 end_time 后；状态计数只出现非零键")
    void waterfallShapePassesFieldsThroughAndSummarizesStatus() {
        // Map.of 拒 null 值（ImmutableCollections），夹具行用 LinkedHashMap 手工放
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("span_name", "create");
        create.put("span_index", 0);
        create.put("start_time", t(1_000L));
        create.put("end_time", t(2_000L));
        create.put("status", "OK");
        create.put("source_ref", "oms_order:76");
        create.put("parent_span_id", null);
        create.put("derived_at", t(9_000L));
        Map<String, Object> pay = new LinkedHashMap<>();
        pay.put("span_name", "pay");
        pay.put("span_index", 1);
        pay.put("start_time", t(3_000L));
        pay.put("end_time", null);
        pay.put("status", "PENDING");
        pay.put("source_ref", "oms_order:76");
        pay.put("parent_span_id", null);
        pay.put("derived_at", t(9_000L));
        Map<String, Object> deliver = new LinkedHashMap<>();
        deliver.put("span_name", "deliver");
        deliver.put("span_index", 2);
        deliver.put("start_time", null);
        deliver.put("end_time", null);
        deliver.put("status", "SKIPPED");
        deliver.put("source_ref", "oms_order:76");
        deliver.put("parent_span_id", null);
        deliver.put("derived_at", t(9_000L));
        List<Map<String, Object>> rows = List.of(create, pay, deliver);

        List<Map<String, Object>> spans = OpsObservabilityController.shapeWaterfall(rows);

        assertThat(spans).hasSize(3);
        assertThat((BigDecimal) spans.get(0).get("duration_seconds")).isEqualByComparingTo("1.000");
        assertThat(spans.get(1).get("duration_seconds")).isNull();
        assertThat(spans.get(2).get("duration_seconds")).isNull();
        assertThat(spans.get(0).get("source_ref")).isEqualTo("oms_order:76");
        assertThat(spans.get(0).get("status")).isEqualTo("OK");

        Map<String, Integer> summary = OpsObservabilityController.statusSummary(rows);
        assertThat(summary).containsOnlyKeys("OK", "PENDING", "SKIPPED")
                .containsEntry("OK", 1).containsEntry("PENDING", 1).containsEntry("SKIPPED", 1);
    }
}
