package com.dev.mall.admin.ops.incident;

import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;

import com.dev.mall.common.api.CommonResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Q-P3 定向调查业务层判据（不连库）：非法域不碰库、事件不存在 404、活动运行冲突 409、
 * 成功建 run + 写 INVESTIGATE 审计并返回 202/Location、并发唯一键冲突 409。
 */
class OpsIncidentInvestigateServiceTest {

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

    @Test
    @DisplayName("domain 缺失/非法/非大写 ⇒ 400 INVESTIGATE_DOMAIN_INVALID，且不打开数据库连接")
    void invalidDomainRejectedBeforeOpeningConnection() throws Exception {
        for (Map<String, Object> body : new Map[]{
                Map.of(), Map.of("domain", "a"), Map.of("domain", "Z"), Map.of("domain", 1)}) {
            ResponseEntity<CommonResult<Map<String, Object>>> r =
                    service.investigate("INC-1", body, "admin:9");
            CommonResult<Map<String, Object>> result = r.getBody();
            assertThat(result).isNotNull();
            assertThat(result.getCode()).isEqualTo(400);
            assertThat(result.getMessage()).contains("INVESTIGATE_DOMAIN_INVALID");
        }
        verify(dataSource, never()).getConnection();
    }

    @Test
    @DisplayName("事件不存在 ⇒ 404 INCIDENT_NOT_FOUND")
    void missingIncidentReturnsNotFound() throws Exception {
        when(repository.incidentIdByNo(connection, "INC-NOPE")).thenReturn(null);
        ResponseEntity<CommonResult<Map<String, Object>>> r =
                service.investigate("INC-NOPE", Map.of("domain", "A"), "admin:9");
        assertThat(r.getBody()).isNotNull();
        assertThat(r.getBody().getCode()).isEqualTo(404);
        assertThat(r.getBody().getMessage()).contains("INCIDENT_NOT_FOUND");
        verify(repository, never()).insertInvestigationRun(any(), anyLong(), anyString());
    }

    @Test
    @DisplayName("已有进行中的诊断/调查运行 ⇒ 409 INVESTIGATE_RUN_IN_PROGRESS，不建新 run")
    void activeRunConflicts() throws Exception {
        when(repository.incidentIdByNo(connection, "INC-1")).thenReturn(Map.of("id", 5L));
        when(repository.activeDiagnosisRunId(connection, 5L)).thenReturn(33L);

        ResponseEntity<CommonResult<Map<String, Object>>> r =
                service.investigate("INC-1", Map.of("domain", "A"), "admin:9");

        assertThat(r.getBody()).isNotNull();
        assertThat(r.getBody().getCode()).isEqualTo(409);
        assertThat(r.getBody().getMessage()).contains("INVESTIGATE_RUN_IN_PROGRESS");
        verify(repository, never()).insertInvestigationRun(any(), anyLong(), anyString());
    }

    @Test
    @DisplayName("成功：写带域标记的 run 与 INVESTIGATE 审计，返回 202 + Location")
    void createsDirectedRunAndAudit() throws Exception {
        when(repository.incidentIdByNo(connection, "INC-1")).thenReturn(Map.of("id", 5L));
        when(repository.activeDiagnosisRunId(connection, 5L)).thenReturn(null);
        when(repository.insertInvestigationRun(eq(connection), eq(5L), anyString())).thenReturn(88L);

        ResponseEntity<CommonResult<Map<String, Object>>> r =
                service.investigate("INC-1", Map.of("domain", "C"), "admin:9");

        assertThat(r.getStatusCode().value()).isEqualTo(202);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo("/ops/diagnoses/88");
        assertThat(r.getBody()).isNotNull();
        assertThat(r.getBody().getData())
                .containsEntry("run_id", 88L)
                .containsEntry("status", "QUEUED")
                .containsEntry("domain", "C")
                .containsEntry("poll_url", "/ops/diagnoses/88");
        verify(repository).insertInvestigationRun(eq(connection), eq(5L),
                org.mockito.ArgumentMatchers.contains("\"directed_investigation\""));
        verify(repository).insertInvestigationRun(eq(connection), eq(5L),
                org.mockito.ArgumentMatchers.contains("\"domain\":\"C\""));
        verify(repository).insertInvestigationAudit(eq(connection), eq(5L), eq("admin:9"),
                org.mockito.ArgumentMatchers.contains("\"run_id\":88"),
                eq("incident:5:INVESTIGATE:88"));
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("并发撞活动 run 唯一键 ⇒ 回滚并返回 409，不伪装成功")
    void uniqueActiveRunConflictMapsTo409() throws Exception {
        when(repository.incidentIdByNo(connection, "INC-1")).thenReturn(Map.of("id", 5L));
        when(repository.activeDiagnosisRunId(connection, 5L)).thenReturn(null);
        when(repository.insertInvestigationRun(eq(connection), eq(5L), anyString()))
                .thenThrow(new SQLIntegrityConstraintViolationException(
                        "Duplicate entry '5' for key 'ops_diagnosis_run.uk_ops_run_active'"));

        ResponseEntity<CommonResult<Map<String, Object>>> r =
                service.investigate("INC-1", Map.of("domain", "B"), "admin:9");

        assertThat(r.getBody()).isNotNull();
        assertThat(r.getBody().getCode()).isEqualTo(409);
        assertThat(r.getBody().getMessage()).contains("INVESTIGATE_RUN_IN_PROGRESS");
        verify(connection, org.mockito.Mockito.atLeastOnce()).rollback();
        verify(connection, never()).commit();
    }

    @Test
    @DisplayName("定向调查不推进事件状态、不改修复计划（service 不调用任何业务更新）")
    void doesNotTouchIncidentStatusOrPlans() throws Exception {
        when(repository.incidentIdByNo(connection, "INC-1")).thenReturn(Map.of("id", 5L));
        when(repository.activeDiagnosisRunId(connection, 5L)).thenReturn(null);
        when(repository.insertInvestigationRun(eq(connection), eq(5L), anyString())).thenReturn(89L);

        service.investigate("INC-1", Map.of("domain", "D"), "admin:9");

        verify(repository, never()).closeIncident(any(), anyString());
        verify(repository, never()).updateIncidentOwner(any(), anyString(), any());
        verify(repository, never()).insertNoteAudit(any(), anyLong(), anyString(), anyString(), anyString());
        verify(repository, never()).insertCloseAudit(any(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }
}
