package com.dev.mall.admin.ops.observability;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.ops.observability.OpsDashboardService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * MallOps 运维总览接口：{@code GET /ops/dashboard}，一次返回六段数据加三段 L4b 指标。
 *
 * <p>F-P3-2 起本类只做转交：参数校验、响应信封、错误码、服务健康探测与 30 秒缓存在
 * {@link OpsDashboardService}，全部 SQL 在 {@code OpsDashboardRepository}。
 * 类名、网址、参数、返回形状与拆分前一致；契约说明见业务类的类注释。
 *
 * <p>整类受 {@code mall.ops.enabled} 控制；{@code /ops/**} 在 admin 登录校验范围内。
 */
@Controller
@Hidden
@Tag(name = "OpsDashboardController", description = "MallOps 运维总览只读接口")
@RequestMapping("/ops/dashboard")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsDashboardController {

    private final OpsDashboardService dashboardService;

    public OpsDashboardController(OpsDashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    /** 六段总览。参数非法时返回带固定错误码的结构化错误。 */
    @Operation(summary = "运维总览（KPI/趋势/类型分布/服务健康/修复结果/最近事件）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> dashboard(
            @RequestParam(value = "range", required = false, defaultValue = "24h") String range,
            @RequestParam(value = "distWindow", required = false, defaultValue = "6h") String distWindow) {
        return dashboardService.dashboard(range, distWindow);
    }
}
