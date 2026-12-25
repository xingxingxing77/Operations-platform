package com.dev.mall.admin.ops.incident;

import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;

import com.dev.mall.common.api.CommonResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 事件写口三个「平时撞不到」的恢复分支（台账 F3-R04，不连库）。
 *
 * <p>三支代码原先没有测试盯着：① 撞活动事件唯一键后回读不到活动事件，重新插入；② 事件号撞号后重试，
 * 第 6 次成功；③ 连续 6 次撞号后用尽，返回固定文案。另加一条：关单审计撞唯一键（重放）后仍提交。
 *
 * <p>做法：数据库类用替身，按调用次序抛 {@link SQLIntegrityConstraintViolationException}，消息里的键名
 * 与真实 MySQL 1062 一致；连接用替身，只观察 {@code rollback/commit} 次数。事件号随机源不注入接缝——
 * 撞号由替身直接在 insert 处抛出，不依赖随机数真的重复。
 */
class OpsIncidentServiceRecoveryTest {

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
    @DisplayName("撞活动事件唯一键后回读不到活动事件 ⇒ 重新插入并成功（created=true）")
    void reportReinsertsWhenActiveIncidentLeftTheActiveSet() throws Exception {
        when(repository.orderIdBySn(connection, "SN-R04")).thenReturn(Map.of("id", 1L));
        when(repository.insertIncident(any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                any(), any()))
                .thenThrow(dup("uk_ops_incident_fp_active"))
                .thenReturn(10L);
        when(repository.activeIncidentByFingerprint(any(), anyString())).thenReturn(null);
        when(repository.incidentRow(any(), anyString()))
                .thenReturn(new LinkedHashMap<>(Map.of("id", 10L, "incident_no", "INC-R04")));

        CommonResult<Map<String, Object>> r = service.report(
                Map.of("order_sn", "SN-R04", "title", "测试报障", "description", "详情"), "op");

        assertThat(r.getCode()).as("重新插入成功 ⇒ 200").isEqualTo(200);
        assertThat(r.getData()).containsEntry("created", true);
        verify(repository, times(2)).insertIncident(
                any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(), any(), any());
        verify(repository).activeIncidentByFingerprint(any(), anyString());
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("事件号前 5 次撞号、第 6 次成功 ⇒ 重试 6 次后返回成功")
    void reportRetriesIncidentNoCollisionFiveTimesThenSucceeds() throws Exception {
        when(repository.orderIdBySn(connection, "SN-R04")).thenReturn(Map.of("id", 1L));
        when(repository.insertIncident(any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                any(), any()))
                .thenThrow(dup("uk_ops_incident_no"))
                .thenThrow(dup("uk_ops_incident_no"))
                .thenThrow(dup("uk_ops_incident_no"))
                .thenThrow(dup("uk_ops_incident_no"))
                .thenThrow(dup("uk_ops_incident_no"))
                .thenReturn(11L);
        when(repository.incidentRow(any(), anyString()))
                .thenReturn(new LinkedHashMap<>(Map.of("id", 11L, "incident_no", "INC-R04-6")));

        CommonResult<Map<String, Object>> r = service.report(
                Map.of("order_sn", "SN-R04", "title", "测试报障", "description", "详情"), "op");

        assertThat(r.getCode()).as("第 6 次成功 ⇒ 200").isEqualTo(200);
        verify(repository, times(6)).insertIncident(
                any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(), any(), any());
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("连续 6 次撞事件号 ⇒ 返回固定文案，不伪装成功")
    void reportFailsAfterSixIncidentNoCollisions() throws Exception {
        when(repository.orderIdBySn(connection, "SN-R04")).thenReturn(Map.of("id", 1L));
        when(repository.insertIncident(any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                any(), any()))
                .thenThrow(dup("uk_ops_incident_no"));

        CommonResult<Map<String, Object>> r = service.report(
                Map.of("order_sn", "SN-R04", "title", "测试报障", "description", "详情"), "op");

        assertThat(r.getCode()).as("重试用尽 ⇒ 500").isEqualTo(500);
        assertThat(r.getMessage()).contains("事件号重生成超限/归并互斥未收敛");
        verify(repository, times(6)).insertIncident(
                any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(), any(), any());
        verify(connection, times(0)).commit();
    }

    @Test
    @DisplayName("关单审计撞唯一键（重放）⇒ 吞掉重复键并照常提交")
    void closeSwallowsDuplicateAuditAndStillCommits() throws Exception {
        when(repository.incidentIdAndStatus(connection, "INC-R04")).thenReturn(Map.of("id", 5L, "status", 4));
        when(repository.closeIncident(connection, "INC-R04")).thenReturn(1);
        doThrow(dup("uk_ops_audit_event_key")).when(repository)
                .insertCloseAudit(any(), anyLong(), anyString(), anyString(), anyString(), anyString());
        when(repository.incidentRow(connection, "INC-R04"))
                .thenReturn(new LinkedHashMap<>(Map.of("incident_no", "INC-R04", "status", 6)));

        CommonResult<Map<String, Object>> r = service.close("INC-R04", Map.of("reason", "已处理"), "op");

        assertThat(r.getCode()).as("审计重放被吞 ⇒ 仍返回成功").isEqualTo(200);
        verify(connection, times(1)).commit();
        verify(connection, times(0)).rollback();
    }

    private static SQLIntegrityConstraintViolationException dup(String key) {
        return new SQLIntegrityConstraintViolationException(
                "Duplicate entry 'probe' for key '" + key + "'");
    }
}
