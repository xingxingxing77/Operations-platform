package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisRepository;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;
import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 多步写事务的运行时保护（台账 F3-R01 / F3-R02 的审查补强，不连库）。
 *
 * <p>补的是两类「静态检查盯不住」的回退：
 * <ul>
 *   <li><b>失败不撤销</b>：删掉报障 / 关单 / 诊断里的 rollback，不连库测试原先仍全绿；本类让第二步写入失败，
 *       断言 {@code rollback} 恰好 1 次、{@code commit} 0 次。</li>
 *   <li><b>一次调用要了几次连接</b>：只数源码里 {@code dataSource.getConnection()} 的文字次数，用别名另开
 *       连接或在审计步骤另开连接都发现不了；本类在每次调用后直接验证数据源只被要过 1 次连接。</li>
 * </ul>
 *
 * <p>边界：替身连接只观察 commit/rollback 次数，不执行 SQL；真实 SQL 的提交后果仍由连库用例覆盖。
 */
class OpsWriteTransactionRuntimeTest {

    private DataSource dataSource;
    private Connection connection;
    private OpsIncidentRepository incidentRepository;
    private OpsIncidentService incidentService;
    private OpsDiagnosisRepository diagnosisRepository;
    private OpsDiagnosisService diagnosisService;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        incidentRepository = mock(OpsIncidentRepository.class);
        incidentService = new OpsIncidentService(dataSource, incidentRepository);
        diagnosisRepository = mock(OpsDiagnosisRepository.class);
        diagnosisService = new OpsDiagnosisService(
                dataSource, diagnosisRepository, mock(PortalAiTicketClient.class), null);
    }

    // ------------------------------------------------------------------
    // 失败路径：先撤销，不提交
    // ------------------------------------------------------------------

    @Test
    @DisplayName("报障写证据失败 ⇒ rollback 1 次、commit 0 次")
    void reportRollsBackWhenEvidenceWriteFails() throws Exception {
        when(incidentRepository.orderIdBySn(connection, "SN-1")).thenReturn(Map.of("id", 1L));
        when(incidentRepository.insertIncident(any(), anyString(), anyString(), anyString(), anyLong(), anyString(),
                anyString(), any(), any()))
                .thenReturn(10L);
        doThrow(new SQLException("evidence write failed")).when(incidentRepository)
                .insertEvidence(any(), anyLong(), anyString(), anyString());

        clearInvocations(dataSource, connection);
        CommonResult<Map<String, Object>> r = incidentService.report(
                Map.of("order_sn", "SN-1", "title", "补丁测试"), "op");

        assertThat(r.getCode()).as("写证据失败必须返回 500").isEqualTo(500);
        verify(connection, times(1)).rollback();
        verify(connection, never()).commit();
        verify(dataSource, times(1)).getConnection();
    }

    @Test
    @DisplayName("关单写审计失败（非重复键）⇒ rollback 1 次、commit 0 次")
    void closeRollsBackWhenAuditWriteFails() throws Exception {
        when(incidentRepository.incidentIdAndStatus(connection, "INC-1"))
                .thenReturn(Map.of("id", 5L, "status", 4));
        when(incidentRepository.closeIncident(connection, "INC-1")).thenReturn(1);
        doThrow(new SQLException("audit write failed")).when(incidentRepository)
                .insertCloseAudit(any(), anyLong(), anyString(), anyString(), anyString(), anyString());

        clearInvocations(dataSource, connection);
        CommonResult<Map<String, Object>> r = incidentService.close(
                "INC-1", Map.of("reason", "已处理"), "op");

        assertThat(r.getCode()).as("写审计失败必须返回 500").isEqualTo(500);
        verify(connection, times(1)).rollback();
        verify(connection, never()).commit();
        verify(dataSource, times(1)).getConnection();
    }

    @Test
    @DisplayName("新建诊断写审计失败 ⇒ rollback 1 次、commit 0 次")
    void diagnoseRollsBackWhenCreateAuditFails() throws Exception {
        when(diagnosisRepository.incidentIdByNo(connection, "INC-1")).thenReturn(Map.of("id", 5L));
        when(diagnosisRepository.activeRun(connection, 5L)).thenReturn(null);
        when(diagnosisRepository.insertRun(connection, 5L, null)).thenReturn(9L);
        doThrow(new SQLException("audit write failed")).when(diagnosisRepository)
                .insertCreateAudit(any(), anyLong(), anyString(), anyString(), anyString());

        clearInvocations(dataSource, connection);
        ResponseEntity<CommonResult<Map<String, Object>>> r = diagnosisService.diagnose("INC-1", "op");

        assertThat(r.getBody().getCode()).as("写审计失败必须返回 500").isEqualTo(500);
        verify(connection, times(1)).rollback();
        verify(connection, never()).commit();
        verify(dataSource, times(1)).getConnection();
    }

    // ------------------------------------------------------------------
    // 成功路径：一次调用只要一条连接
    // ------------------------------------------------------------------

    @Test
    @DisplayName("报障回读失败 ⇒ rollback 1 次、commit 0 次（回读在提交前，不留「报失败但已提交」）")
    void reportReadbackFailureRollsBackBeforeCommit() throws Exception {
        when(incidentRepository.orderIdBySn(connection, "SN-1")).thenReturn(Map.of("id", 1L));
        when(incidentRepository.insertIncident(any(), anyString(), anyString(), anyString(), anyLong(), anyString(),
                anyString(), any(), any()))
                .thenReturn(10L);
        when(incidentRepository.incidentRow(any(), anyString())).thenReturn(null);

        clearInvocations(dataSource, connection);
        CommonResult<Map<String, Object>> r = incidentService.report(
                Map.of("order_sn", "SN-1", "title", "补丁测试"), "op");

        assertThat(r.getCode()).as("回读失败必须返回 500").isEqualTo(500);
        assertThat(r.getMessage()).isEqualTo("WRITE_FAILED");
        verify(connection, times(1)).rollback();
        verify(connection, never()).commit();
        verify(dataSource, times(1)).getConnection();
    }

    @Test
    @DisplayName("报障成功 ⇒ 数据源只被要过 1 次连接、提交 1 次，且回读在提交之前")
    void reportSuccessUsesOneConnection() throws Exception {
        when(incidentRepository.orderIdBySn(connection, "SN-1")).thenReturn(Map.of("id", 1L));
        when(incidentRepository.insertIncident(any(), anyString(), anyString(), anyString(), anyLong(), anyString(),
                anyString(), any(), any()))
                .thenReturn(10L);
        when(incidentRepository.incidentRow(any(), anyString()))
                .thenReturn(new LinkedHashMap<>(Map.of("id", 10L, "incident_no", "INC-1")));

        clearInvocations(dataSource, connection, incidentRepository);
        CommonResult<Map<String, Object>> r = incidentService.report(
                Map.of("order_sn", "SN-1", "title", "补丁测试"), "op");

        assertThat(r.getCode()).isEqualTo(200);
        verify(dataSource, times(1)).getConnection();
        verify(connection, times(1)).commit();
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(incidentRepository, connection);
        order.verify(incidentRepository).incidentRow(any(), anyString());
        order.verify(connection).commit();
    }

    @Test
    @DisplayName("关单成功 ⇒ 数据源只被要过 1 次连接、提交 1 次")
    void closeSuccessUsesOneConnection() throws Exception {
        when(incidentRepository.incidentIdAndStatus(connection, "INC-1"))
                .thenReturn(Map.of("id", 5L, "status", 4));
        when(incidentRepository.closeIncident(connection, "INC-1")).thenReturn(1);
        when(incidentRepository.incidentRow(connection, "INC-1"))
                .thenReturn(new LinkedHashMap<>(Map.of("incident_no", "INC-1", "status", 6)));

        clearInvocations(dataSource, connection);
        CommonResult<Map<String, Object>> r = incidentService.close(
                "INC-1", Map.of("reason", "已处理"), "op");

        assertThat(r.getCode()).isEqualTo(200);
        verify(dataSource, times(1)).getConnection();
        verify(connection, times(1)).commit();
    }

    @Test
    @DisplayName("新建诊断成功 ⇒ 数据源只被要过 1 次连接、提交 1 次")
    void diagnoseSuccessUsesOneConnection() throws Exception {
        when(diagnosisRepository.incidentIdByNo(connection, "INC-1")).thenReturn(Map.of("id", 5L));
        when(diagnosisRepository.activeRun(connection, 5L)).thenReturn(null);
        when(diagnosisRepository.insertRun(connection, 5L, null)).thenReturn(9L);

        clearInvocations(dataSource, connection);
        ResponseEntity<CommonResult<Map<String, Object>>> r = diagnosisService.diagnose("INC-1", "op");

        assertThat(r.getStatusCode().value()).isEqualTo(202);
        verify(dataSource, times(1)).getConnection();
        verify(connection, times(1)).commit();
    }
}
