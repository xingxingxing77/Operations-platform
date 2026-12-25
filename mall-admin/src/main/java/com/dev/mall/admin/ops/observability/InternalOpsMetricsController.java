package com.dev.mall.admin.ops.observability;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.observability.MetricsSnapshotCollector;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * C-P2 指标快照只读接口：给 mall-ai 的指标采集作业按周期取"进程自身读数"。
 *
 * <p>挂在 {@code /internal/} 前缀下，由 mall-common 的 {@code InternalAuthConfig} 统一要求
 * {@code X-Mall-Internal-Token}（与 InternalSeckillStockController 同一形态），不额外写守卫。
 * 只 GET、零写：快照由采集作业落到 {@code ops_observation_snapshot}，本接口不碰数据库。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsMetricsController", description = "JVM/HTTP/连接池指标快照（内部只读）")
@RequestMapping("/internal/ops")
public class InternalOpsMetricsController {

    @Autowired
    private MetricsSnapshotCollector metricsSnapshotCollector;

    @Operation(summary = "一次指标快照（时间窗=进程启动至今；缺项在 missing 里逐项列出）")
    @RequestMapping(value = "/metrics-snapshot", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> snapshot() {
        return CommonResult.success(metricsSnapshotCollector.snapshot());
    }
}
