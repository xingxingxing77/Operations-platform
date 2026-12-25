package com.dev.mall.admin.ops.incident;

import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;

import com.dev.mall.common.api.CommonResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 人工报障可选 domain/severity 的入参校验与传参（不连库）。
 *
 * <p>重点：非法 domain/severity 在打开连接前拒绝（含 order_sn 不存在也先报参数错）；
 * 缺省不改变旧三键行为；显式 domain/severity 传入 insertIncident 与 CREATE 审计 detail。
 */
class OpsIncidentReportInputTest {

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
    @DisplayName("非法 domain/severity ⇒ 400 固定错码且不打开数据库连接（校验先于 order_sn 查询）")
    void invalidDomainAndSeverityRejectedBeforeConnecting() throws Exception {
        String[][] cases = {
                {"{\"order_sn\":\"NO-SUCH\",\"title\":\"t\",\"domain\":\"Z\"}", "INCIDENT_DOMAIN_INVALID"},
                {"{\"order_sn\":\"SN\",\"title\":\"t\",\"domain\":\"a\"}", "INCIDENT_DOMAIN_INVALID"},
                {"{\"order_sn\":\"NO-SUCH\",\"title\":\"t\",\"severity\":5}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"SN\",\"title\":\"t\",\"severity\":0}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"SN\",\"title\":\"t\",\"severity\":\"high\"}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"SN\",\"title\":\"t\",\"severity\":1.5}", "INCIDENT_SEVERITY_INVALID"},
        };
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String[] c : cases) {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = mapper.readValue(c[0], Map.class);
            CommonResult<Map<String, Object>> r = service.report(body, "admin:9");
            assertThat(r.getCode()).as(c[0]).isEqualTo(400);
            assertThat(r.getMessage()).as(c[0]).contains(c[1]);
        }
        verify(dataSource, never()).getConnection();
    }

    @Test
    @DisplayName("显式 domain/severity 传入 insertIncident 并追加到 CREATE 审计 detail；旧三键保持 null/原 detail")
    void optionalKeysArePassedThroughAndAudited() throws Exception {
        when(repository.orderIdBySn(connection, "SN")).thenReturn(Map.of("id", 1L));
        when(repository.insertIncident(eq(connection), anyString(), anyString(), eq("MANUAL_REPORT"),
                eq(1L), eq("SN"), eq("t"), eq(1), eq("C"))).thenReturn(10L);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("incident_no", "INC-1");
        row.put("domain", "C");
        when(repository.incidentRow(eq(connection), anyString())).thenReturn(row);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("order_sn", "SN");
        body.put("title", "t");
        body.put("domain", "C");
        body.put("severity", 1);
        CommonResult<Map<String, Object>> r = service.report(body, "admin:9");
        assertThat(r.getCode()).isEqualTo(200);
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(repository).insertCreateAudit(eq(connection), eq(10L), eq("admin:9"), detail.capture(), anyString());
        assertThat(detail.getValue()).contains("\"domain\":\"C\"").contains("\"severity\":1")
                .contains("\"order_sn\":\"SN\"");
        verify(connection, times(1)).commit();

        when(repository.insertIncident(eq(connection), anyString(), anyString(), eq("MANUAL_REPORT"),
                eq(1L), eq("SN"), eq("legacy"), isNull(), isNull())).thenReturn(11L);
        Map<String, Object> row2 = new LinkedHashMap<>();
        row2.put("incident_no", "INC-2");
        when(repository.incidentRow(eq(connection), anyString())).thenReturn(row2);
        CommonResult<Map<String, Object>> legacy = service.report(
                Map.of("order_sn", "SN", "title", "legacy"), "admin:9");
        assertThat(legacy.getCode()).isEqualTo(200);
        ArgumentCaptor<String> legacyDetail = ArgumentCaptor.forClass(String.class);
        verify(repository, times(2)).insertCreateAudit(eq(connection), anyLong(), eq("admin:9"),
                legacyDetail.capture(), anyString());
        String legacyJson = legacyDetail.getAllValues().get(1);
        assertThat(legacyJson).doesNotContain("\"domain\"").doesNotContain("\"severity\"");
    }
}
