package com.dev.mall.admin.ops.incident;

import com.dev.mall.common.api.CommonResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 标记误报写口（AG-P1，规则见方案 MallOps-Agent架构重构/09 §3）：
 * 仅活动态可标、幂等、非活动态 409、非法原因/空说明 400、未知事件 404、同指纹历史只读聚合不屏蔽新事件。
 *
 * <p>不连库：数据库类与连接用替身；替身按调用次序抛唯一键冲突或返回固定行。
 */
class OpsIncidentFalsePositiveTest {

    private DataSource dataSource;
    private Connection connection;
    private OpsIncidentRepository repository;
    private OpsIncidentService service;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        repository = mock(OpsIncidentRepository.class);
        when(dataSource.getConnection()).thenReturn(connection);
        service = new OpsIncidentService(dataSource, repository);
    }

    private static Map<String, Object> activeIncident() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 9L);
        row.put("status", 1);
        return row;
    }

    private static Map<String, Object> incidentRowAfterFp() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 9L);
        row.put("incident_no", "INC-FP-1");
        row.put("status", 7);
        row.put("plan_status", null);
        row.put("latest_run_status", null);
        return row;
    }

    private static SQLIntegrityConstraintViolationException dup(String key) {
        return new SQLIntegrityConstraintViolationException(
                "Duplicate entry 'probe' for key '" + key + "'");
    }

    /** 与 OpsIncidentService 的 event_key 拼法对齐：incident:{id}:FALSE_POSITIVE:{actor}:{sha16(reason|note)}。 */
    private static String repeatEventKey() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest("threshold_sensitive|阈值过敏感，非真实故障".getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
            if (hex.length() == 16) {
                break;
            }
            hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return "incident:9:FALSE_POSITIVE:admin:3:" + hex;
    }

    @Test
    @DisplayName("活动态标误报 ⇒ status=7、写审计 1 条、回读行 status_label=误报")
    void activeIncidentCanBeMarkedFalsePositive() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-FP-1")).thenReturn(activeIncident());
        when(repository.markFalsePositive(connection, "INC-FP-1")).thenReturn(1);
        when(repository.incidentRow(connection, "INC-FP-1")).thenReturn(incidentRowAfterFp());

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "threshold_sensitive", "note", "阈值过敏感，非真实故障"), "admin:3");

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData()).containsEntry("status", 7);
        assertThat(r.getData()).containsEntry("status_label", "误报");
        verify(repository, times(1)).markFalsePositive(connection, "INC-FP-1");
        verify(repository, times(1)).insertFalsePositiveAudit(eq(connection), eq(9L), eq("admin:3"),
                eq("OPEN"), anyString(), anyString());
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("已收敛到误报（status=7）重放同原因同说明 ⇒ 同 key 审计已存在则幂等返回当前行，不重复更新")
    void repeatSubmitIsIdempotent() throws Exception {
        String eventKey = repeatEventKey();
        when(repository.incidentIdAndStatus(connection, "INC-FP-1"))
                .thenReturn(Map.of("id", 9L, "status", 7));
        when(repository.auditByEventKey(connection, eventKey)).thenReturn(Map.of("id", 88L, "event_key", eventKey));
        when(repository.incidentRow(connection, "INC-FP-1")).thenReturn(incidentRowAfterFp());

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "threshold_sensitive", "note", "阈值过敏感，非真实故障"), "admin:3");

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData()).containsEntry("status", 7);
        assertThat(r.getData()).containsEntry("status_label", "误报");
        verify(repository, never()).markFalsePositive(any(), anyString());
        verify(repository, never()).insertFalsePositiveAudit(any(), anyLong(), anyString(), anyString(),
                anyString(), anyString());
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("status=7 但同 key 审计不存在（不是同一次提交）⇒ 409 INCIDENT_NOT_MARKABLE_FP")
    void falsePositiveStatusWithoutMatchingAuditIsRejectedWith409() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-FP-1"))
                .thenReturn(Map.of("id", 9L, "status", 7));
        when(repository.auditByEventKey(connection, repeatEventKey())).thenReturn(null);

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "threshold_sensitive", "note", "阈值过敏感，非真实故障"), "admin:3");

        assertThat(r.getCode()).isEqualTo(409);
        assertThat(r.getMessage()).contains("INCIDENT_NOT_MARKABLE_FP");
        verify(repository, never()).markFalsePositive(any(), anyString());
        verify(repository, never()).insertFalsePositiveAudit(any(), anyLong(), anyString(), anyString(),
                anyString(), anyString());
        verify(connection, never()).commit();
    }

    @Test
    @DisplayName("活动态写审计撞唯一键且同 key 审计确实存在 ⇒ 吞掉重复键并照常提交")
    void auditUniqueViolationWithExistingAuditIsTolerated() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-FP-1")).thenReturn(activeIncident());
        when(repository.markFalsePositive(connection, "INC-FP-1")).thenReturn(1);
        doThrow(dup("uk_ops_audit_event_key")).when(repository)
                .insertFalsePositiveAudit(any(), anyLong(), anyString(), anyString(), anyString(), anyString());
        when(repository.auditByEventKey(connection, repeatEventKey())).thenReturn(Map.of("id", 88L));
        when(repository.incidentRow(connection, "INC-FP-1")).thenReturn(incidentRowAfterFp());

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "threshold_sensitive", "note", "阈值过敏感，非真实故障"), "admin:3");

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData()).containsEntry("status", 7);
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("写审计撞唯一键但同 key 审计不存在 ⇒ 不吞，走 WRITE_FAILED 并回滚")
    void auditUniqueViolationWithoutExistingAuditIsWriteFailed() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-FP-1")).thenReturn(activeIncident());
        when(repository.markFalsePositive(connection, "INC-FP-1")).thenReturn(1);
        doThrow(dup("uk_ops_audit_event_key")).when(repository)
                .insertFalsePositiveAudit(any(), anyLong(), anyString(), anyString(), anyString(), anyString());
        when(repository.auditByEventKey(connection, repeatEventKey())).thenReturn(null);

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "threshold_sensitive", "note", "阈值过敏感，非真实故障"), "admin:3");

        assertThat(r.getCode()).isEqualTo(500);
        assertThat(r.getMessage()).contains("WRITE_FAILED");
        verify(connection, never()).commit();
        verify(connection, times(1)).rollback();
    }

    @Test
    @DisplayName("非活动态（已解决/已关闭）⇒ 409 INCIDENT_NOT_MARKABLE_FP，不写审计")
    void nonActiveIncidentIsRejectedWith409() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-FP-2"))
                .thenReturn(Map.of("id", 10L, "status", 4));

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-2",
                Map.of("reason_code", "other", "note", "不是误报"), "admin:3");

        assertThat(r.getCode()).isEqualTo(409);
        assertThat(r.getMessage()).contains("INCIDENT_NOT_MARKABLE_FP");
        verify(repository, never()).markFalsePositive(any(), anyString());
        verify(repository, never()).insertFalsePositiveAudit(any(), anyLong(), anyString(), anyString(),
                anyString(), anyString());
    }

    @Test
    @DisplayName("非法 reason_code ⇒ 400 FALSE_POSITIVE_REASON_INVALID（不碰数据库）")
    void invalidReasonIsRejectedWith400() throws Exception {
        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "whatever", "note", "说明"), "admin:3");

        assertThat(r.getCode()).isEqualTo(400);
        assertThat(r.getMessage()).contains("FALSE_POSITIVE_REASON_INVALID");
        verifyNoDatabase();
    }

    @Test
    @DisplayName("空说明/超长说明 ⇒ 400 FALSE_POSITIVE_NOTE_REQUIRED（不碰数据库）")
    void blankOrTooLongNoteIsRejectedWith400() throws Exception {
        CommonResult<Map<String, Object>> blank = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "other", "note", "  "), "admin:3");
        assertThat(blank.getCode()).isEqualTo(400);
        assertThat(blank.getMessage()).contains("FALSE_POSITIVE_NOTE_REQUIRED");

        String tooLong = "a".repeat(501);
        CommonResult<Map<String, Object>> longNote = service.markFalsePositive("INC-FP-1",
                Map.of("reason_code", "other", "note", tooLong), "admin:3");
        assertThat(longNote.getCode()).isEqualTo(400);
        assertThat(longNote.getMessage()).contains("FALSE_POSITIVE_NOTE_REQUIRED");
        verifyNoDatabase();
    }

    @Test
    @DisplayName("未知事件号 ⇒ 404 INCIDENT_NOT_FOUND")
    void unknownIncidentIsRejectedWith404() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-NOPE")).thenReturn(null);

        CommonResult<Map<String, Object>> r = service.markFalsePositive("INC-NOPE",
                Map.of("reason_code", "other", "note", "说明"), "admin:3");

        assertThat(r.getCode()).isEqualTo(404);
        assertThat(r.getMessage()).contains("INCIDENT_NOT_FOUND");
        verify(repository, never()).markFalsePositive(any(), anyString());
    }

    @Test
    @DisplayName("同指纹历史只读聚合：另一条同指纹事件详情带 fingerprint_false_positive_history 且不被屏蔽")
    void fingerprintHistoryIsReadOnlyAggregate() throws Exception {
        Map<String, Object> detailIncident = new LinkedHashMap<>();
        detailIncident.put("id", 20L);
        detailIncident.put("incident_no", "INC-FP-2");
        detailIncident.put("status", 1);
        detailIncident.put("plan_status", null);
        detailIncident.put("latest_run_status", null);
        when(repository.incidentWithDomain(connection, "INC-FP-2")).thenReturn(detailIncident);
        when(repository.latestPlan(connection, 20L)).thenReturn(null);
        when(repository.latestDiagnosis(connection, 20L)).thenReturn(null);
        when(repository.fingerprintFalsePositiveHistory(connection, "INC-FP-2"))
                .thenReturn(Map.of("count", 1L, "last_at", "2026-12-29 12:00:00"));

        CommonResult<Map<String, Object>> r = service.detail("INC-FP-2");

        assertThat(r.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> incident = (Map<String, Object>) r.getData().get("incident");
        assertThat(incident).containsKey("fingerprint_false_positive_history");
        @SuppressWarnings("unchecked")
        Map<String, Object> history = (Map<String, Object>) incident.get("fingerprint_false_positive_history");
        assertThat(history).containsEntry("count", 1L);
        // 只读聚合：详情读口不触发任何写
        verify(repository, never()).markFalsePositive(any(), anyString());
        verify(repository, never()).insertFalsePositiveAudit(any(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    private void verifyNoDatabase() throws Exception {
        verify(repository, never()).incidentIdAndStatus(any(), anyString());
        verify(repository, never()).markFalsePositive(any(), anyString());
    }

    @Test
    @DisplayName("详情读口：同指纹历史查询失败只省略该字段，主数据仍 200")
    void fingerprintHistoryFailureDoesNotBreakDetail() throws Exception {
        Map<String, Object> detailIncident = new LinkedHashMap<>();
        detailIncident.put("id", 21L);
        detailIncident.put("incident_no", "INC-FP-3");
        detailIncident.put("status", 1);
        detailIncident.put("plan_status", null);
        detailIncident.put("latest_run_status", null);
        when(repository.incidentWithDomain(connection, "INC-FP-3")).thenReturn(detailIncident);
        when(repository.latestPlan(connection, 21L)).thenReturn(null);
        when(repository.latestDiagnosis(connection, 21L)).thenReturn(null);
        when(repository.fingerprintFalsePositiveHistory(connection, "INC-FP-3"))
                .thenThrow(new SQLException("query failed"));

        CommonResult<Map<String, Object>> r = service.detail("INC-FP-3");

        assertThat(r.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> incident = (Map<String, Object>) r.getData().get("incident");
        assertThat(incident).doesNotContainKey("fingerprint_false_positive_history");
        assertThat(incident).containsEntry("incident_no", "INC-FP-3");
    }
}
