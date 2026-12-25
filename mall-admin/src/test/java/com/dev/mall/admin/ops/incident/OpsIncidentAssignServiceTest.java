package com.dev.mall.admin.ops.incident;

import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;

import com.dev.mall.common.api.CommonResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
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
 * 事件负责人指派口的业务层行为（不连库）。
 *
 * <p>覆盖：请求体校验不碰数据库、目标同值 no-op（不 UPDATE/不写审计）、正常指派/取消指派、
 * 同一 transition 审计唯一键冲突走 duplicate=true、目标账号不存在与审计失败回滚。
 * 真实 SQL/授权/并发后果由 {@code OpsIncidentAssignIT} 与列级授权探针覆盖。
 */
class OpsIncidentAssignServiceTest {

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
    @DisplayName("缺键/非整数/负数/类型不对 ⇒ 400 固定错码，且不打开数据库连接")
    void invalidOwnerValuesAreRejectedBeforeOpeningConnection() throws Exception {
        java.util.List<Map<String, Object>> bodies = new java.util.ArrayList<>();
        bodies.add(new LinkedHashMap<>());
        bodies.add(Map.of("owner_admin_id", "3"));
        bodies.add(Map.of("owner_admin_id", -1));
        bodies.add(Map.of("owner_admin_id", 1.5));
        bodies.add(Map.of("owner_admin_id", true));
        bodies.add(Map.of("owner_admin_id", java.util.List.of()));
        for (Map<String, Object> body : bodies) {
            CommonResult<Map<String, Object>> r = service.assign("INC-1", body, "admin:9");
            assertThat(r.getCode()).as("body=" + body).isEqualTo(400);
            assertThat(r.getMessage()).as("body=" + body).contains("INCIDENT_OWNER_INVALID");
        }
        verify(dataSource, never()).getConnection();
    }

    @Test
    @DisplayName("目标与当前负责人相同 ⇒ changed=false、不 UPDATE、不写审计、仍提交")
    void sameOwnerIsNoOp() throws Exception {
        when(repository.lockIncidentOwner(connection, "INC-1"))
                .thenReturn(row(5L, 3L));
        when(repository.incidentRow(connection, "INC-1"))
                .thenReturn(row(5L, 3L));

        CommonResult<Map<String, Object>> r = service.assign("INC-1", Map.of("owner_admin_id", 3), "admin:9");

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData().get("changed")).isEqualTo(false);
        assertThat(r.getData().get("duplicate")).isEqualTo(false);
        verify(repository, never()).updateIncidentOwner(any(), anyString(), any());
        verify(repository, never()).insertAssignAudit(any(), anyLong(), anyString(), anyString(), anyString());
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("正常指派/取消指派：校验目标账号、只更新 owner 列、写 ASSIGN 审计并回读")
    void assignAndCancelWriteOwnerAndAudit() throws Exception {
        when(repository.lockIncidentOwner(connection, "INC-1")).thenReturn(row(5L, null));
        when(repository.adminById(connection, 3L)).thenReturn(Map.of("id", 3L));
        when(repository.updateIncidentOwner(connection, "INC-1", 3L)).thenReturn(1);
        when(repository.incidentRow(connection, "INC-1")).thenReturn(row(5L, 3L));

        CommonResult<Map<String, Object>> assigned = service.assign("INC-1", Map.of("owner_admin_id", 3), "admin:9");
        assertThat(assigned.getCode()).isEqualTo(200);
        assertThat(assigned.getData().get("changed")).isEqualTo(true);
        assertThat(assigned.getData().get("duplicate")).isEqualTo(false);
        verify(repository).updateIncidentOwner(connection, "INC-1", 3L);
        verify(repository).insertAssignAudit(eq(connection), eq(5L), eq("admin:9"),
                anyString(), anyString());
        verify(connection, times(1)).commit();

        when(repository.lockIncidentOwner(connection, "INC-1")).thenReturn(row(5L, 3L));
        when(repository.updateIncidentOwner(connection, "INC-1", null)).thenReturn(1);
        when(repository.incidentRow(connection, "INC-1")).thenReturn(row(5L, null));
        Map<String, Object> clearBody = new LinkedHashMap<>();
        clearBody.put("owner_admin_id", null);
        CommonResult<Map<String, Object>> cleared = service.assign("INC-1", clearBody, "admin:9");
        assertThat(cleared.getCode()).isEqualTo(200);
        assertThat(cleared.getData().get("changed")).isEqualTo(true);
        verify(repository).updateIncidentOwner(connection, "INC-1", null);
    }

    @Test
    @DisplayName("同一 transition 重放命中审计唯一键 ⇒ duplicate=true 且仍提交")
    void repeatedTransitionReturnsDuplicateTrue() throws Exception {
        when(repository.lockIncidentOwner(connection, "INC-1")).thenReturn(row(5L, 3L));
        when(repository.adminById(connection, 4L)).thenReturn(Map.of("id", 4L));
        when(repository.updateIncidentOwner(connection, "INC-1", 4L)).thenReturn(1);
        doThrow(dup("uk_ops_audit_event_key")).when(repository)
                .insertAssignAudit(any(), anyLong(), anyString(), anyString(), anyString());
        when(repository.auditByEventKey(any(), anyString())).thenReturn(Map.of("id", 21L));
        when(repository.incidentRow(connection, "INC-1")).thenReturn(row(5L, 4L));

        CommonResult<Map<String, Object>> r = service.assign("INC-1", Map.of("owner_admin_id", 4), "admin:9");

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData().get("duplicate")).isEqualTo(true);
        assertThat(r.getData().get("changed")).isEqualTo(true);
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("不存在的负责人 ⇒ 400、零更新零审计；审计写入失败 ⇒ WRITE_FAILED 并回滚")
    void unknownOwnerAndAuditFailureRollBack() throws Exception {
        when(repository.lockIncidentOwner(connection, "INC-1")).thenReturn(row(5L, null));
        when(repository.adminById(connection, 999L)).thenReturn(null);
        CommonResult<Map<String, Object>> notFound = service.assign("INC-1", Map.of("owner_admin_id", 999), "admin:9");
        assertThat(notFound.getCode()).isEqualTo(400);
        assertThat(notFound.getMessage()).contains("INCIDENT_OWNER_NOT_FOUND");
        verify(repository, never()).updateIncidentOwner(any(), anyString(), any());
        verify(repository, never()).insertAssignAudit(any(), anyLong(), anyString(), anyString(), anyString());
        verify(connection, never()).commit();

        when(repository.adminById(connection, 3L)).thenReturn(Map.of("id", 3L));
        when(repository.updateIncidentOwner(connection, "INC-1", 3L)).thenReturn(1);
        doThrow(new SQLException("audit write failed")).when(repository)
                .insertAssignAudit(any(), anyLong(), anyString(), anyString(), anyString());
        CommonResult<Map<String, Object>> failed = service.assign("INC-1", Map.of("owner_admin_id", 3), "admin:9");
        assertThat(failed.getCode()).isEqualTo(500);
        assertThat(failed.getMessage()).isEqualTo("WRITE_FAILED");
        verify(connection, never()).commit();
        verify(connection, org.mockito.Mockito.atLeastOnce()).rollback();
    }

    private static Map<String, Object> row(Long id, Long ownerAdminId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("owner_admin_id", ownerAdminId);
        return row;
    }

    private static SQLIntegrityConstraintViolationException dup(String key) {
        return new SQLIntegrityConstraintViolationException("Duplicate entry 'probe' for key '" + key + "'");
    }
}
