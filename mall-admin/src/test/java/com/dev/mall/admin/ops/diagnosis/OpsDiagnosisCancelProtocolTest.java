package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisRepository;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 取消过程的协议异常文案（台账 F3-R11，不连库）。
 *
 * <p>数据层原先直接持有两条中文文案；F-P3-FIX-3 改为数据层只回稳定码
 * （{@code NO_RESULT_SET} / {@code EMPTY_RESULT_SET}），中文文案由业务层还原。
 * 本测试钉住：两条稳定码仍还原成与拆分前逐字相同的消息，正常结果码的 202 路径不受影响。
 */
class OpsDiagnosisCancelProtocolTest {

    private Connection connection;
    private OpsDiagnosisRepository repository;
    private OpsDiagnosisService service;

    @BeforeEach
    void setUp() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        repository = mock(OpsDiagnosisRepository.class);
        when(dataSource.getConnection()).thenReturn(connection);
        service = new OpsDiagnosisService(dataSource, repository, mock(PortalAiTicketClient.class), null);
    }

    @Test
    @DisplayName("过程没有结果集 ⇒ WRITE_FAILED：ops_request_cancel 未返回结果")
    void noResultSetKeepsLegacyMessage() throws Exception {
        when(repository.requestCancel(connection, 7L, "admin:1"))
                .thenReturn(new OpsDiagnosisRepository.CancelOutcome("NO_RESULT_SET", null, null, null));

        ResponseEntity<CommonResult<Map<String, Object>>> r = service.cancel(7L, "admin:1");

        assertThat(r.getBody().getCode()).isEqualTo(500);
        assertThat(r.getBody().getMessage()).isEqualTo("WRITE_FAILED：ops_request_cancel 未返回结果");
    }

    @Test
    @DisplayName("结果集为空 ⇒ WRITE_FAILED：ops_request_cancel 结果为空")
    void emptyResultSetKeepsLegacyMessage() throws Exception {
        when(repository.requestCancel(connection, 7L, "admin:1"))
                .thenReturn(new OpsDiagnosisRepository.CancelOutcome("EMPTY_RESULT_SET", null, null, null));

        ResponseEntity<CommonResult<Map<String, Object>>> r = service.cancel(7L, "admin:1");

        assertThat(r.getBody().getCode()).isEqualTo(500);
        assertThat(r.getBody().getMessage()).isEqualTo("WRITE_FAILED：ops_request_cancel 结果为空");
    }

    @Test
    @DisplayName("正常结果码 CANCEL_REQUESTED ⇒ 202 + Location，协议文案改动不影响主路径")
    void normalResultCodeStillReturns202() throws Exception {
        when(repository.requestCancel(connection, 7L, "admin:1"))
                .thenReturn(new OpsDiagnosisRepository.CancelOutcome(null, "CANCEL_REQUESTED", null, "CANCELLING"));

        ResponseEntity<CommonResult<Map<String, Object>>> r = service.cancel(7L, "admin:1");

        assertThat(r.getStatusCode().value()).isEqualTo(202);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo("/ops/diagnoses/7");
        assertThat(r.getBody().getData()).containsEntry("status", "CANCELLING");
    }
}
