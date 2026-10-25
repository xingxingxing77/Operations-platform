package com.dev.mall.it;

import com.dev.mall.controller.OpsDashboardController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L4b/L4c 运行指标与数据源健康判据（独立 MySQL 容器）。
 *
 * <ul>
 *   <li>四终态分布、比例为 null 的分母边界；</li>
 *   <li>按时收敛分母包含未结束/卡住任务（⛔ 排除）；</li>
 *   <li>排队只用首次领取；直接取消（未开始）不伪造执行耗时；</li>
 *   <li>作业 missing/stale 可见，源 unavailable ⇒ overall=degraded。</li>
 * </ul>
 */
@Tag("integration")
@DisplayName("L4b/L4c 运行指标：终态/收敛/耗时/需人工/作业与源健康")
class OpsDashboardRuntimeIT {

    private static final String INCIDENT_PREFIX = "IT-L4B-";
    private static JdbcTemplate jdbc;
    private static OpsDashboardController controller;

    @BeforeAll
    static void setUpClass() {
        AdminItMiddleware.start();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                AdminItMiddleware.jdbcUrl(), AdminItMiddleware.username(), AdminItMiddleware.password());
        jdbc = new JdbcTemplate(dataSource);
        controller = new OpsDashboardController();
        ReflectionTestUtils.setField(controller, "dataSource", dataSource);
    }

    @BeforeEach
    void seed() {
        cleanup();
        // 4 个终态 + 1 个排队 + 1 个运行中；时间表达式全部由内部常量拼出（无外部输入）
        run(3, sql("300", "10", "20", "20", null), null);
        run(4, sql("300", "60", "10", "35", null), "RUN_ERROR");
        run(5, sql("300", "60", "10", "40", null), "NEEDS_HUMAN");
        run(7, sql("300", null, "10", "45", null), "CANCELLED_BY_REQUEST");
        run(1, "DATE_SUB(NOW(3), INTERVAL 300 SECOND), NULL, NULL,"
                + " DATE_ADD(NOW(3), INTERVAL 100 SECOND)", null);
        run(2, sql("400", "300", null, "-1", null), null);   // deadline -1s：截止已过但未结束

        jdbc.update("INSERT INTO ops_job_heartbeat (job_id, instance_id, enabled, last_heartbeat_at,"
                + " last_success_at, deadline_at) VALUES ('ops_worker','it',1,NOW(3),NOW(3),"
                + " DATE_ADD(NOW(3), INTERVAL 60 SECOND))");
        jdbc.update("INSERT INTO ops_job_heartbeat (job_id, instance_id, enabled, last_heartbeat_at,"
                + " last_success_at) VALUES ('ops_detect','it',1,DATE_SUB(NOW(3), INTERVAL 999 SECOND),"
                + " DATE_SUB(NOW(3), INTERVAL 999 SECOND))");
        // ops_observe 刻意不写 ⇒ 必须显示 missing

        observation("redis", "complete", null);
        observation("rabbitmq", "unavailable", "TIMEOUT");
    }

    /** 生成 `create_time, started_at, finished_at, convergence_deadline_at` 四个表达式（秒数相对 NOW）。 */
    private static String sql(String createAgo, String startedAgo, String finishedAgo,
                              String deadlineAgo, String ignored) {
        return at("create_time", createAgo, true) + ", "
                + at("started_at", startedAgo, true) + ", "
                + at("finished_at", finishedAgo, true) + ", "
                + at("convergence_deadline_at", deadlineAgo, true);
    }

    private static String at(String column, String seconds, boolean ignoredPast) {
        if (seconds == null) {
            return "NULL";
        }
        boolean future = seconds.startsWith("+");
        int value = Math.abs(Integer.parseInt(seconds.replace("+", "")));
        String direction = future ? "DATE_ADD" : "DATE_SUB";
        return direction + "(NOW(3), INTERVAL " + value + " SECOND)";
    }

    private static void run(int status, String timeExpressions, String terminalReason) {
        jdbc.update("INSERT INTO ops_diagnosis_run (incident_id, status, create_time, started_at,"
                        + " finished_at, convergence_deadline_at, terminal_reason)"
                        + " VALUES (" + nextIncidentId() + "," + status + ","
                        + timeExpressions + ","
                        + (terminalReason == null ? "NULL" : "'" + terminalReason + "'") + ")");
    }

    private static int incidentSeq = 1;

    private static int nextIncidentId() {
        return 9_900_000 + (incidentSeq++);
    }

    private static void observation(String source, String completeness, String errorCode) {
        jdbc.update("INSERT INTO ops_observation_snapshot (observation_id, source, observed_at,"
                        + " completeness, error_code, metrics, collector_version)"
                        + " VALUES (?,?,NOW(3),?,?,NULL,'ops-observe/v1')",
                "it-l4b:" + source, source, completeness, errorCode);
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    private static void cleanup() {
        jdbc.update("DELETE FROM ops_diagnosis_run WHERE incident_id >= 9900000");
        jdbc.update("DELETE FROM ops_job_heartbeat WHERE instance_id = 'it'");
        jdbc.update("DELETE FROM ops_observation_snapshot WHERE observation_id LIKE 'it-l4b:%'");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> runtime() throws Exception {
        try (Connection conn = jdbc.getDataSource().getConnection()) {
            LocalDateTime now = jdbc.queryForObject("SELECT NOW(3)", LocalDateTime.class);
            return (Map<String, Object>) ReflectionTestUtils.invokeMethod(
                    controller, "diagnosisRuntime", conn, now.minusHours(1), now.plusMinutes(1));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> pipeline() throws Exception {
        try (Connection conn = jdbc.getDataSource().getConnection()) {
            LocalDateTime now = jdbc.queryForObject("SELECT NOW(3)", LocalDateTime.class);
            return (Map<String, Object>) ReflectionTestUtils.invokeMethod(
                    controller, "pipelineHealth", conn, now);
        }
    }

    @Test
    void terminalDistributionAndRatios() throws Exception {
        Map<String, Object> terminal = (Map<String, Object>) runtime().get("terminal");
        assertThat(terminal.get("total")).isEqualTo(4L);
        Map<String, Long> counts = (Map<String, Long>) terminal.get("counts");
        assertThat(counts).containsEntry("3", 1L).containsEntry("4", 1L)
                .containsEntry("5", 1L).containsEntry("7", 1L);
        Map<String, Double> ratios = (Map<String, Double>) terminal.get("ratios");
        assertThat(ratios.get("3")).isEqualTo(0.25);
    }

    @Test
    void onTimeDenominatorIncludesUnfinishedTasks() throws Exception {
        Map<String, Object> onTime = (Map<String, Object>) runtime().get("on_time");
        assertThat(onTime.get("denominator")).isEqualTo(5L);   // 四条终态 + 运行中那条（截止已过）
        assertThat(onTime.get("numerator")).isEqualTo(1L);     // 只有第一条按时
        assertThat((Double) onTime.get("ratio")).isEqualTo(0.2);
    }

    @Test
    void queueAndExecutionDurationsDoNotInventSamples() throws Exception {
        Map<String, Object> data = runtime();
        Map<String, Object> queue = (Map<String, Object>) data.get("queue");
        assertThat(queue.get("sample")).isEqualTo(4);          // 只有 started_at 非空的进样本
        assertThat(queue.get("p50_seconds")).isEqualTo(240.0);
        assertThat(queue.get("max_seconds")).isEqualTo(290L);
        assertThat(queue.get("unclaimed")).isEqualTo(1L);      // 取消的未开始任务不算未领取，它在终态
        Map<String, Object> execution = (Map<String, Object>) data.get("execution");
        assertThat(execution).doesNotContainKey("7");          // 直接取消未开始 ⇒ 无执行耗时
        assertThat(((Map<String, Object>) execution.get("3")).get("sample")).isEqualTo(1);
    }

    @Test
    void needsHumanIsNotAnAliasOfStatus5Alone() throws Exception {
        Map<String, Object> human = (Map<String, Object>) runtime().get("needs_human");
        assertThat(human.get("count")).isEqualTo(1L);
        assertThat((Map<String, Long>) human.get("by_reason")).containsEntry("NEEDS_HUMAN", 1L);
    }

    @Test
    void pipelineShowsStaleAndMissingYetHealthyWorker() throws Exception {
        Map<String, Object> health = pipeline();
        assertThat(health.get("overall")).isEqualTo("degraded");
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) health.get("jobs");
        Map<String, String> status = new java.util.LinkedHashMap<>();
        for (Map<String, Object> row : jobs) {
            status.put(String.valueOf(row.get("job_id")), String.valueOf(row.get("status")));
        }
        assertThat(status).containsEntry("ops_worker", "healthy")
                .containsEntry("ops_detect", "stale")
                .containsEntry("ops_observe", "missing");
        List<Map<String, Object>> sources = (List<Map<String, Object>>) health.get("sources");
        assertThat(sources).extracting(row -> row.get("source"))
                .containsExactlyInAnyOrder("redis", "rabbitmq");
    }
}
