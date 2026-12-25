package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.admin.ops.observability.OpsObservabilityService;
import com.dev.mall.admin.ops.observability.OpsDashboardService;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;
import com.dev.mall.admin.ops.incident.OpsIncidentService;
import com.dev.mall.admin.ops.repair.OpsRepairPlanService;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运维业务层的日志名闸（台账 F3-R08，不启动容器）。
 *
 * <p>拆三层后日志类别名从接口类变成业务类；如果运维看板/告警规则按旧类名过滤，新日志会漏。
 * 修法是业务类的 logger 显式沿用旧接口类全名，本测试用反射读回 logger 名逐条钉住。
 *
 * <p>边界：只证明 logger 名与旧接口类一致，不证明现网日志过滤规则真的按这个名配置（那在 Nacos/采集侧）。
 */
class OpsLoggerNameTest {

    @Test
    void serviceLoggersUseLegacyControllerNames() throws Exception {
        Map<Class<?>, String> expected = new LinkedHashMap<>();
        expected.put(OpsObservabilityService.class, "com.dev.mall.admin.ops.observability.OpsObservabilityController");
        expected.put(OpsDashboardService.class, "com.dev.mall.admin.ops.observability.OpsDashboardController");
        expected.put(OpsDiagnosisService.class, "com.dev.mall.admin.ops.diagnosis.OpsDiagnosisController");
        expected.put(OpsIncidentService.class, "com.dev.mall.admin.ops.incident.OpsIncidentController");
        expected.put(OpsRepairPlanService.class, "com.dev.mall.admin.ops.repair.OpsRepairPlanController");

        for (Map.Entry<Class<?>, String> e : expected.entrySet()) {
            Field field = e.getKey().getDeclaredField("LOGGER");
            field.setAccessible(true);
            Logger logger = (Logger) field.get(null);
            assertThat(logger.getName())
                    .as("%s 的 logger 名必须沿用旧接口类全名，按旧类名过滤的告警才不会漏", e.getKey().getSimpleName())
                    .isEqualTo(e.getValue())
                    .isNotEqualTo(e.getKey().getName());
        }
    }
}
