package com.dev.mall.admin.ops.observability;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.ops.observability.OpsObservabilityService;
import com.dev.mall.admin.ops.common.OpsViewNormals;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 可观测读面（L1b/L1c/L1d/L1e/L1f）：订单唯一解析、业务阶段时间线、消息逐次尝试、中间件观察快照、
 * 订单关联 trace 与单条 trace 的 span、集中日志只读查询。
 *
 * <p>F-P3-1 起本类只做转交：校验、响应信封、错误分档与外部读口调用在
 * {@link OpsObservabilityService}，SQL 在 {@code OpsObservabilityRepository}。
 * 类名、网址、方法签名、返回形状与拆分前一致；四个纯函数（类型白名单、瀑布整形、状态计数、耗时）
 * 仍留在本类，供业务层与形状测试直接调用。
 *
 * <p>与 {@link OpsTraceController} 的分工：那是旧版订单时间线（history/returns/incidents/executions 四段）；
 * 本控制器读的是补课线的新事实表，形状按 `plan1/补课线/L1-交易链路监控.md` §10 的草案。
 *
 * <p>整类受 {@code mall.ops.enabled} 控制；{@code /ops/**} 在 admin 登录校验范围内。
 */
@Controller
@Hidden
@Tag(name = "OpsObservabilityController", description = "MallOps 可观测读面（事实/消息/观察/trace/logs）")
@RequestMapping("/ops/observability")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsObservabilityController {

    /** waterfall 的 trace_kind 白名单：与 ops_trace_span.trace_kind 枚举三值对齐（P5-1），新枚举两处同步。 */

    private final OpsObservabilityService observabilityService;

    public OpsObservabilityController(OpsObservabilityService observabilityService) {
        this.observabilityService = observabilityService;
    }

    @Operation(summary = "订单唯一解析（order_sn 不唯一时返回 409 + 候选，不取最新）")
    @RequestMapping(value = "/orders/resolve", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> resolve(
            @RequestParam(value = "order_sn", required = false) String orderSn,
            @RequestParam(value = "object_type", required = false) String objectType,
            @RequestParam(value = "object_id", required = false) String objectId) {
        return observabilityService.resolve(orderSn, objectType, objectId);
    }

    @Operation(summary = "业务阶段时间线（事实表；缺端/倒挂不补零）")
    @RequestMapping(value = "/orders/{orderId}/timeline", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> timeline(
            @PathVariable("orderId") long orderId,
            @RequestParam(value = "flow_kind", required = false) String flowKind,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        return observabilityService.timeline(orderId, flowKind, limit);
    }

    @Operation(summary = "消息逐次尝试证据（L1d）")
    @RequestMapping(value = "/messages", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> messages(
            @RequestParam(value = "order_id", required = false) Long orderId,
            @RequestParam(value = "message_id", required = false) String messageId,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        return observabilityService.messages(orderId, messageId, limit);
    }

    @Operation(summary = "中间件只读观察快照（L1f）")
    @RequestMapping(value = "/observations", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> observations(
            @RequestParam(value = "source", required = false) String source,
            @RequestParam(value = "order_id", required = false) Long orderId,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        return observabilityService.observations(source, orderId, limit);
    }

    @Operation(summary = "服务级拓扑（T-P1；只输出真实 Zipkin 服务节点与同 trace 跨服务父子边）")
    @RequestMapping(value = "/service-map", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> serviceMap(
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "env", required = false) String env) {
        return observabilityService.serviceMap(window, env);
    }

    @Operation(summary = "按服务指标时序与依赖（T-P2；固定桶 + 与拓扑同源依赖；空桶不补 0）")
    @RequestMapping(value = "/service-metrics", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> serviceMetrics(
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "step", required = false) String step) {
        return observabilityService.serviceMetrics(service, window, step);
    }

    @Operation(summary = "按服务最近样本链路（Z-P4；只读窗口 trace 摘要，⛔ 造数据）")
    @RequestMapping(value = "/service-traces", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> serviceTraces(
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "limit", required = false) String limit) {
        return observabilityService.serviceTraces(service, window, limit);
    }

    @Operation(summary = "集中日志查询（L1e；至少一个关联标识）")
    @RequestMapping(value = "/logs", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> logs(
            @RequestParam(value = "order_id", required = false) String orderId,
            @RequestParam(value = "object_type", required = false) String objectType,
            @RequestParam(value = "object_id", required = false) String objectId,
            @RequestParam(value = "correlation_id", required = false) String correlationId,
            @RequestParam(value = "run_id", required = false) String runId,
            @RequestParam(value = "trace_id", required = false) String traceId,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        return observabilityService.logs(orderId, objectType, objectId, correlationId, runId, traceId,
                level, service, from, to, limit);
    }

    @Operation(summary = "订单关联 trace（L1c；存储不可用单独标记）")
    @RequestMapping(value = "/orders/{orderId}/traces", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> orderTraces(
            @PathVariable("orderId") String orderId,
            @RequestParam(value = "run_id", required = false) Long runId,
            @RequestParam(value = "limit", required = false, defaultValue = "20") int limit) {
        return observabilityService.orderTraces(orderId, runId, limit);
    }

    @Operation(summary = "单条 trace 的 span 与关联（L1c；completeness 分档）")
    @RequestMapping(value = "/traces/{traceId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> traceDetail(@PathVariable("traceId") String traceId) {
        return observabilityService.traceDetail(traceId);
    }

    @Operation(summary = "trace span 瀑布（kind=ORDER/AGENT_RUN/REPAIR_PLAN；无派生行 404，⛔ 不造假耗时）")
    @RequestMapping(value = "/trace-spans/{kind}/{traceId}/waterfall", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> traceSpanWaterfall(@PathVariable("kind") String kind,
                                                                @PathVariable("traceId") String traceId) {
        return observabilityService.traceSpanWaterfall(kind, traceId);
    }

    /** kind 白名单归一（大小写不敏感）；不在表内返回 null（调用方 400）。 */
    public static String normalizeSpanKind(String kind) {
        return OpsViewNormals.normalizeSpanKind(kind);
    }

    /** 瀑布行整形：追加 duration_seconds（end−start 秒，任一端 NULL ⇒ null），其余逐字段透传。 */
    public static List<Map<String, Object>> shapeWaterfall(List<Map<String, Object>> rows) {
        return OpsViewNormals.shapeWaterfall(rows);
    }

    /** 按状态计数（PENDING/OK/SKIPPED/MISSING/FAILED 只出现非零键）。 */
    public static Map<String, Integer> statusSummary(List<Map<String, Object>> rows) {
        return OpsViewNormals.statusSummary(rows);
    }

    /** end−start 的秒数（BigDecimal 定标 3 位毫秒，无浮点尾数）；任一端 NULL 返回 null（缺段不编 0）。 */
    public static BigDecimal durationSeconds(Object start, Object end) {
        return OpsViewNormals.durationSeconds(start, end);
    }
}
