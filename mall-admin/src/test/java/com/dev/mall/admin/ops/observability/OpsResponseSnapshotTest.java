package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisRepository;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;
import com.dev.mall.admin.ops.repair.OpsRepairPlanRepository;
import com.dev.mall.admin.ops.repair.OpsRepairPlanService;

import com.dev.mall.admin.ops.observability.OpsDashboardRepository;
import com.dev.mall.admin.ops.observability.OpsDashboardService;
import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;
import com.dev.mall.admin.ops.observability.OpsObservabilityRepository;
import com.dev.mall.admin.ops.observability.OpsObservabilityService;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.observability.LogStore;
import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 四个运维读面的返回体快照（台账 F3-R09，不连库）。
 *
 * <p>背景：前五批拆分只用字段级断言，没有「拆前/拆后逐字节快照」；返回体里没被断言到的字段
 * （多一个、少一个、null 变有值）改动时，测试不一定红。本类用固定夹具调用四个服务，把完整返回体
 * 序列化成 JSON 快照；除时间字段外逐字节比对。
 *
 * <p>快照口径：① 对象键按字典序排序（不校验插入顺序，避免 `Map.of` 的迭代顺序导致假红）；
 * ② 名字以 {@code _at} / {@code _time} 结尾且非 null 的值统一写成 {@code "<time>"}，时间变化不算差异，
 * 但 null 与有值的差异仍会被抓到；③ 快照文件在 {@code mall-admin/src/test/resources/ops-snapshots/}。
 *
 * <p>更新快照（确认改动是有意的之后）：<br>
 * {@code OPS_SNAPSHOT_UPDATE=1 mvn -o -pl mall-admin test -Dtest=OpsResponseSnapshotTest}
 */
class OpsResponseSnapshotTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final Pattern TIME_KEY = Pattern.compile(".*(_at|_time)$");
    private static final String TIME_PLACEHOLDER = "<time>";

    @Test
    @DisplayName("可观测 · trace 瀑布：spans 形状、duration_seconds 与状态计数")
    void observabilityWaterfallSnapshot() throws Exception {
        OpsObservabilityRepository repository = mock(OpsObservabilityRepository.class);
        Timestamp start = Timestamp.valueOf("2026-12-14 10:00:00");
        Timestamp oneSecondLater = Timestamp.valueOf("2026-12-14 10:00:01");
        Timestamp twoSecondsLater = Timestamp.valueOf("2026-12-14 10:00:02");
        when(repository.traceSpans("ORDER", "trace-1")).thenReturn(List.of(
                map("span_name", "order.create", "span_index", 1, "parent_span_id", null,
                        "start_time", start, "end_time", oneSecondLater,
                        "status", "OK", "source_ref", "evt:1", "derived_at", start),
                map("span_name", "order.pay", "span_index", 2, "parent_span_id", "sp-1",
                        "start_time", start, "end_time", twoSecondsLater,
                        "status", "FAILED", "source_ref", "evt:2", "derived_at", start)));

        OpsObservabilityService service = new OpsObservabilityService(
                repository, mock(TraceStore.class), mock(LogStore.class));

        assertSnapshot("observability-waterfall",
                service.traceSpanWaterfall("order", "trace-1"));
    }

    @Test
    @DisplayName("总览 · dashboard：六段 + L4b 扩展段的键与值")
    void dashboardOverviewSnapshot() throws Exception {
        OpsDashboardRepository repository = mock(OpsDashboardRepository.class);
        Connection conn = mock(Connection.class);
        LocalDateTime now = LocalDateTime.of(2026, 12, 14, 10, 0);
        LocalDateTime windowStart = now.minusHours(24);
        when(repository.open()).thenReturn(conn);
        when(repository.dbNow(conn)).thenReturn(now);
        when(repository.repairAggregates(conn, windowStart, now)).thenReturn(new long[]{3, 1, 0, 0, 0, 4});
        when(repository.kpis(conn, now, windowStart, 0.75))
                .thenReturn(map("active_incidents", 2L, "created_today", 4L, "success_rate", 0.75));
        when(repository.trend(conn, now, 24))
                .thenReturn(List.of(map("bucket", "2026-12-14 09:00", "total", 2L, "resolved", 1L)));
        when(repository.typeDistribution(eq(conn), eq(now), any()))
                .thenReturn(List.of(map("type", "PAY_ORDER_MISMATCH", "count", 2L)));
        when(repository.severityDistribution(eq(conn), eq(now), any()))
                .thenReturn(List.of(map("bucket", "2026-12-14T09:45:00", "severity", 1, "count", 2L)));
        when(repository.recent(conn))
                .thenReturn(List.of(map("incident_no", "INC-1", "status", 2, "title", "probe")));
        when(repository.diagnosisRuntime(conn, windowStart, now))
                .thenReturn(map("runs", 5L, "failed", 1L));
        when(repository.pipelineHealth(conn, now))
                .thenReturn(map("mysql", "ok", "redis", "ok"));
        when(repository.incidentMetrics(conn, now, 24)).thenReturn(map(
                "open_by_severity", map("1", 1L, "2", 2L, "3", 0L, "4", 0L),
                "open_yesterday", 2L,
                "open_delta_yesterday", 1L,
                "avg_handle_minutes_prev", 120.5,
                "avg_handle_minutes_delta", -10.25,
                "avg_handle_trend", List.of(
                        map("bucket", "2026-12-08T00:00:00", "avg_handle_minutes", null),
                        map("bucket", "2026-12-09T00:00:00", "avg_handle_minutes", null),
                        map("bucket", "2026-12-10T00:00:00", "avg_handle_minutes", null),
                        map("bucket", "2026-12-11T00:00:00", "avg_handle_minutes", null),
                        map("bucket", "2026-12-12T00:00:00", "avg_handle_minutes", null),
                        map("bucket", "2026-12-13T00:00:00", "avg_handle_minutes", null),
                        map("bucket", "2026-12-14T00:00:00", "avg_handle_minutes", 150.0)),
                "week_events", 4L,
                "week_resolved", 3L,
                "last_week_events", 2L,
                "week_delta_events", 2L,
                "week_resolved_rate", 0.75));

        OpsDashboardService service = new OpsDashboardService(repository, null, "", 0.05d);

        assertSnapshot("dashboard-overview", service.dashboard("24h", "1h"));
    }

    @Test
    @DisplayName("事件 · detail：事件本体 + 最新计划 + 最新诊断三段")
    void incidentDetailSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsIncidentRepository repository = mock(OpsIncidentRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        Timestamp detectedAt = Timestamp.valueOf("2026-12-14 09:00:00");
        when(repository.incidentWithDomain(conn, "INC-1")).thenReturn(map(
                "id", 5L, "incident_no", "INC-1", "status", 2, "severity", 2,
                "type", "PAY_ORDER_MISMATCH", "title", "probe", "order_sn", "SN-1",
                "detected_at", detectedAt, "create_time", detectedAt,
                "owner_admin_id", 7L, "owner_username", "ops-owner", "owner_nick_name", "运维负责人"));
        when(repository.latestPlan(conn, 5L)).thenReturn(map(
                "id", 7L, "status", 3, "action", "reconcile_order_payment", "version", 2));
        when(repository.latestDiagnosis(conn, 5L)).thenReturn(map(
                "id", 9L, "status", 2, "model_version", "m1", "create_time", detectedAt));

        OpsIncidentService service = new OpsIncidentService(dataSource, repository);

        assertSnapshot("incident-detail", service.detail("INC-1"));
    }

    @Test
    @DisplayName("诊断 · detail：运行字段 + 事件拼装的 agents_summary")
    void diagnosisDetailSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsDiagnosisRepository repository = mock(OpsDiagnosisRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        Timestamp startedAt = Timestamp.valueOf("2026-12-14 10:00:00");
        Timestamp finishedAt = Timestamp.valueOf("2026-12-14 10:00:05");
        when(repository.runById(conn, 9L)).thenReturn(map(
                "id", 9L, "incident_id", 5L, "status", 2,
                "hypotheses", "[]", "missing_evidence", "[]", "diagnosis", "{}", "step_trace", "[]",
                "model_version", "m1", "create_time", startedAt,
                "started_at", startedAt, "queue_deadline_at", startedAt, "deadline_at", finishedAt,
                "convergence_deadline_at", finishedAt, "finished_at", finishedAt,
                "terminal_reason", null, "snapshot_version", 1,
                "plan_generation_status", "PENDING", "plan_generation_reason", null,
                "last_event_seq", 3, "heartbeat_at", finishedAt, "health_reason", null));
        when(repository.events(conn, 9L)).thenReturn(List.of(
                map("event_type", "agent.started", "create_time", startedAt,
                        "payload", "{\"agentId\":\"a1\",\"role\":\"INVESTIGATOR\",\"taskId\":\"t1\"}"),
                map("event_type", "agent.completed", "create_time", finishedAt,
                        "payload", "{\"agentId\":\"a1\",\"status\":\"OK\"}")));

        OpsDiagnosisService service = new OpsDiagnosisService(
                dataSource, repository, mock(PortalAiTicketClient.class), null);

        assertSnapshot("diagnosis-detail", service.detail(9L));
    }

    @Test
    @DisplayName("事件列表 · list：分页字段与行字段")
    void incidentListSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsIncidentRepository repository = mock(OpsIncidentRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.countIncidents(eq(conn), any(), any())).thenReturn(1L);
        when(repository.listIncidents(eq(conn), any(), any(), eq(20), eq(0)))
                .thenReturn(List.of(map("id", 5L, "incident_no", "INC-1", "status", 2,
                        "severity", 2, "title", "probe", "resolved_at", null,
                        "owner_admin_id", 7L, "owner_username", "ops-owner", "owner_nick_name", "运维负责人",
                        "create_time", Timestamp.valueOf("2026-12-14 09:00:00"))));
        Map<String, Long> severityCounts = new LinkedHashMap<>();
        severityCounts.put("1", 1L);
        severityCounts.put("2", 0L);
        severityCounts.put("3", 0L);
        severityCounts.put("4", 0L);
        when(repository.severityCounts(eq(conn), any(), any())).thenReturn(severityCounts);

        assertSnapshot("incident-list",
                new OpsIncidentService(dataSource, repository).list(null, null, null, null, null, 1, 20));
    }

    @Test
    @DisplayName("事件证据 · evidence：source_type 派生成 kind")
    void incidentEvidenceSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsIncidentRepository repository = mock(OpsIncidentRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.incidentIdByNo(conn, "INC-1")).thenReturn(Map.of("id", 5L));
        Timestamp createdAt = Timestamp.valueOf("2026-12-14 09:00:00");
        when(repository.evidence(conn, 5L)).thenReturn(List.of(
                map("id", 11L, "source_type", 1, "payload", "{}", "create_time", createdAt),
                map("id", 12L, "source_type", 2, "payload", "{}", "create_time", createdAt)));

        assertSnapshot("incident-evidence",
                new OpsIncidentService(dataSource, repository).evidence("INC-1"));
    }

    @Test
    @DisplayName("事件审计 · audit：审计行字段")
    void incidentAuditSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsIncidentRepository repository = mock(OpsIncidentRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.incidentIdByNo(conn, "INC-1")).thenReturn(Map.of("id", 5L));
        when(repository.audit(conn, 5L)).thenReturn(List.of(
                map("id", 21L, "actor", "op", "action", "CREATE",
                        "before_state", null, "after_state", "OPEN",
                        "create_time", Timestamp.valueOf("2026-12-14 09:00:00"))));

        assertSnapshot("incident-audit",
                new OpsIncidentService(dataSource, repository).audit("INC-1"));
    }

    @Test
    @DisplayName("事件诊断列表 · diagnoses：行补 step_count / duration_ms（未终态 duration_ms 为 null）")
    void incidentDiagnosesSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsIncidentRepository repository = mock(OpsIncidentRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.incidentIdByNo(conn, "INC-1")).thenReturn(Map.of("id", 5L));
        Timestamp createdAt = Timestamp.valueOf("2026-12-14 09:00:00");
        Timestamp finishedAt = Timestamp.valueOf("2026-12-14 09:00:05");
        when(repository.diagnoses(conn, 5L)).thenReturn(List.of(
                map("id", 9L, "status", 3, "create_time", createdAt, "finished_at", finishedAt,
                        "model_version", "m1", "step_count", 3L, "duration_ms", 5000L),
                map("id", 10L, "status", 2, "create_time", createdAt, "finished_at", null,
                        "model_version", "m1", "step_count", 1L, "duration_ms", null)));

        assertSnapshot("incident-diagnoses",
                new OpsIncidentService(dataSource, repository).diagnoses("INC-1"));
    }

    @Test
    @DisplayName("诊断 agents · agents：事件拼装的 Agent 列表")
    void diagnosisAgentsSnapshot() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsDiagnosisRepository repository = mock(OpsDiagnosisRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.runExists(conn, 9L)).thenReturn(true);
        Timestamp startedAt = Timestamp.valueOf("2026-12-14 10:00:00");
        Timestamp finishedAt = Timestamp.valueOf("2026-12-14 10:00:05");
        when(repository.events(conn, 9L)).thenReturn(List.of(
                map("event_type", "agent.started", "create_time", startedAt,
                        "payload", "{\"agentId\":\"a1\",\"role\":\"INVESTIGATOR\",\"taskId\":\"t1\"}"),
                map("event_type", "agent.completed", "create_time", finishedAt,
                        "payload", "{\"agentId\":\"a1\",\"status\":\"OK\"}")));

        assertSnapshot("diagnosis-agents",
                new OpsDiagnosisService(dataSource, repository, mock(PortalAiTicketClient.class), null).agents(9L));
    }

    // ------------------------------------------------------------------
    // 快照读写与时间字段掩码
    // ------------------------------------------------------------------

    private static void assertSnapshot(String name, Object response) throws Exception {
        Path root = findRoot();
        Path dir = root.resolve("mall-admin/src/test/resources/ops-snapshots");
        Path file = dir.resolve(name + ".json");

        JsonNode tree = JSON.valueToTree(response);
        maskTimes(tree);
        String actual = (JSON.writerWithDefaultPrettyPrinter().writeValueAsString(tree) + "\n")
                .replace("\r\n", "\n");

        if ("1".equals(System.getenv("OPS_SNAPSHOT_UPDATE"))) {
            Files.createDirectories(dir);
            Files.writeString(file, actual, StandardCharsets.UTF_8);
        }
        assertThat(file).as("快照文件不存在：%s（用 OPS_SNAPSHOT_UPDATE=1 生成）", file).exists();

        String expected = Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertThat(actual)
                .as("返回体与快照不一致：%s。若改动是有意的，先确认字段变化，再用 OPS_SNAPSHOT_UPDATE=1 更新快照", name)
                .isEqualTo(expected);
    }

    /** 时间键的非 null 值统一写成占位符；null 保留，这样「null 变有值」仍会被抓到。 */
    private static void maskTimes(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            List<String> names = new ArrayList<>();
            obj.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode value = obj.get(name);
                if (TIME_KEY.matcher(name).matches() && value != null && !value.isNull()) {
                    obj.put(name, TIME_PLACEHOLDER);
                } else {
                    maskTimes(value);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (JsonNode item : array) {
                maskTimes(item);
            }
        }
    }

    /** 从当前工作目录向上找仓库根（有 mall-admin 和 document 两个目录）。 */
    private static Path findRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null) {
            if (Files.isDirectory(p.resolve("mall-admin")) && Files.isDirectory(p.resolve("document"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到仓库根（当前目录=" + Path.of("").toAbsolutePath() + "）");
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
