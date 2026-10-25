package com.dev.mall.common.log;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1e 业务键 MDC 绑定：写入/恢复/嵌套/空值跳过四件事离线钉住。
 * 真机读数（2026-10-25）：bind 前后 ops-logs 索引的 order_id 字段从全空串变为可查。
 */
@DisplayName("L1e OpsLogMdc 业务键绑定")
class OpsLogMdcTest {

    @AfterEach
    void cleanMdc() {
        MDC.clear();
    }

    @Test
    void bindSetsKeysAndCloseRemovesThem() {
        assertThat(MDC.get("order_id")).isNull();
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(Map.of("order_id", "285", "event_name", "trace.read"))) {
            assertThat(MDC.get("order_id")).isEqualTo("285");
            assertThat(MDC.get("event_name")).isEqualTo("trace.read");
        }
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("event_name")).isNull();
    }

    @Test
    void closeRestoresPreviousValueInsteadOfBlindlyDeleting() {
        MDC.put("order_id", "9000025");
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(Map.of("order_id", "285"))) {
            assertThat(MDC.get("order_id")).isEqualTo("285");
        }
        assertThat(MDC.get("order_id")).isEqualTo("9000025");
    }

    @Test
    void nullAndEmptyValuesAreSkipped() {
        Map<String, String> fields = new HashMap<>();
        fields.put("order_id", null);
        fields.put("run_id", "");
        fields.put("message_id", "mid-1");
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(fields)) {
            assertThat(MDC.get("order_id")).isNull();
            assertThat(MDC.get("run_id")).isNull();
            assertThat(MDC.get("message_id")).isEqualTo("mid-1");
        }
        assertThat(MDC.get("message_id")).isNull();
    }

    @Test
    void nestedScopesUnwindInOrder() {
        try (OpsLogMdc.Scope outer = OpsLogMdc.bind(Map.of("order_id", "285"))) {
            try (OpsLogMdc.Scope inner = OpsLogMdc.bind(Map.of("order_id", "9000025", "message_id", "mid-2"))) {
                assertThat(MDC.get("order_id")).isEqualTo("9000025");
                assertThat(MDC.get("message_id")).isEqualTo("mid-2");
            }
            // 内层 close 只恢复自己写过的键：order_id 回到外层值，message_id 删除
            assertThat(MDC.get("order_id")).isEqualTo("285");
            assertThat(MDC.get("message_id")).isNull();
        }
        assertThat(MDC.get("order_id")).isNull();
    }

    @Test
    void nullMapIsSafeNoOp() {
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(null)) {
            assertThat(MDC.get("order_id")).isNull();
        }
        // 不抛即过：防御调用方传 null 的路径
    }
}
