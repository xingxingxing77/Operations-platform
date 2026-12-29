package com.dev.mall.admin.ops.incident;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 异常事件读口的展示语义单点（2026-12-19 Q 线重构，见 {@code 方案/异常事件中心重构/00-方案总览.md} §4.1）。
 *
 * <p>把「展示给值班运维看的人话」集中在后端：人话标题、类型/状态/业务域中文名、当前经手环节
 * （替代原负责人）与下一步建议。旧字段一律保留不改语义；本类只给读口行追加可选展示字段。
 *
 * <p>纯函数，不连库、不读时钟、不抛异常：未知值按原值回显，不编造结论。
 */
public final class OpsIncidentDisplay {

    private OpsIncidentDisplay() {
    }

    private static final Map<Integer, String> STATUS_LABELS = Map.of(
            1, "待处理",
            2, "处理中",
            3, "等待修复",
            4, "已解决",
            5, "已升级",
            6, "已关闭",
            7, "误报");

    private static final Map<String, String> TYPE_LABELS = Map.ofEntries(
            Map.entry("SYSTEM_JOB_STALE", "系统作业异常"),
            Map.entry("HTTP_5XX_RATE_HIGH", "接口错误率偏高"),
            Map.entry("HTTP_P99_HIGH", "接口响应变慢"),
            Map.entry("DATASOURCE_POOL_EXHAUSTED", "数据库连接池耗尽"),
            Map.entry("REDIS_MEMORY_HIGH", "Redis 内存占用偏高"),
            Map.entry("PAY_ORDER_MISMATCH", "支付成功但订单状态异常"),
            Map.entry("PAY_AMOUNT_MISMATCH", "支付金额不一致"),
            Map.entry("STOCK_RESERVE_NOT_RELEASED", "库存预留未释放"),
            Map.entry("REFUND_AFTERSALE_MISMATCH", "退款与售后单不一致"),
            Map.entry("PAY_CALLBACK_RETRY", "支付回调反复重试"),
            Map.entry("ORDER_CREATE_LATENCY", "下单接口响应变慢"),
            Map.entry("MQ_CONSUMER_BACKLOG", "消息队列积压"),
            Map.entry("COUPON_SETTLE_DELAY", "优惠券核销延迟"),
            Map.entry("ORDER_TIMEOUT_SWEEP_FAILED", "订单超时取消任务失败"));

    private static final Map<String, String> DOMAIN_LABELS = Map.of(
            "A", "订单交易",
            "B", "支付资金",
            "C", "库存履约",
            "D", "售后营销",
            "E", "消息链路");

    private static final Map<String, String> JOB_LABELS = Map.ofEntries(
            Map.entry("ops_ready_probe", "mall-ai 服务探活"),
            Map.entry("ops_alert_dispatcher", "告警派发任务"),
            Map.entry("ops_metrics_snapshot", "指标快照采集"),
            Map.entry("ops_evidence_backlog", "证据补偿队列"),
            Map.entry("log_ingest", "集中日志采集"),
            Map.entry("log_buffer", "日志采集缓冲"),
            Map.entry("ops_supervisor", "后台作业看护"));

    private static final Pattern SYSTEM_JOB = Pattern.compile(
            "^系统作业异常[:：]\\s*(.+?)\\s*[（(]([^/（）()]+)/([^（）()]+)[）)]$");
    private static final Pattern HTTP_5XX = Pattern.compile(
            "^HTTP 5xx 率超阈值[:：]\\s*([\\d.]+)\\s*>\\s*([\\d.]+)");
    private static final Pattern HTTP_P99 = Pattern.compile(
            "^HTTP 窗口 p99 超阈值[:：]\\s*([\\d.]+)ms\\s*>\\s*([\\d.]+)ms");
    private static final Pattern POOL = Pattern.compile(
            "^数据库连接池耗尽[:：]\\s*active=([\\d.]+)\\s+max=([\\d.]+)");
    private static final Pattern REDIS = Pattern.compile(
            "^Redis 内存占用超阈值[:：]\\s*([\\d.]+)\\s*>\\s*([\\d.]+)");
    private static final Pattern CONSECUTIVE_FAILURES = Pattern.compile("^consecutive_failures_(\\d+)$");

    /**
     * 给事件行补齐展示字段（就地写入）。会消费并移除内部字段 {@code latest_run_status}。
     * 字段空值语义：{@code domain_label} 可为 null（非系统类且域派生不出时不给占位）；
     * {@code treatment_stage_label}/{@code next_suggestion} 恒有中文；未知状态码回显中文兜底。
     */
    public static void decorate(Map<String, Object> row) {
        if (row == null) {
            return;
        }
        String title = asString(row.get("title"));
        String type = asString(row.get("type"));
        Integer status = asInt(row.get("status"));
        Integer planStatus = asIntNullable(row.get("plan_status"));
        Integer latestRunStatus = asIntNullable(row.get("latest_run_status"));
        row.put("title_display", humanTitle(title, type));
        row.put("type_label", typeLabel(type));
        row.put("status_label", statusLabel(status));
        row.put("domain_label", domainLabel(asString(row.get("domain")), type));
        Map<String, Object> stage = treatmentStage(status, planStatus, latestRunStatus);
        String code = (String) stage.get("treatment_stage");
        row.put("treatment_stage", code);
        row.put("treatment_stage_label", stage.get("treatment_stage_label"));
        row.put("needs_my_action", stage.get("needs_my_action"));
        row.put("next_suggestion", nextSuggestion(code));
        // 生命周期推导读 latest_run_status，必须在移除之前调用
        OpsLifecycleDisplay.decorate(row);
        row.remove("latest_run_status");
    }

    public static String humanTitle(String title, String type) {
        String raw = title == null ? "" : title.trim();
        if (raw.isEmpty()) {
            return typeLabel(type);
        }
        Matcher sys = SYSTEM_JOB.matcher(raw);
        if (sys.matches()) {
            String job = jobLabel(sys.group(1).trim());
            String reason = reasonText(sys.group(3).trim());
            return reason.isEmpty() ? job + "异常（" + sys.group(3).trim() + "）" : job + reason;
        }
        Matcher http5xx = HTTP_5XX.matcher(raw);
        if (http5xx.find()) {
            return "接口 5xx 错误率 " + percentText(http5xx.group(1)) + "，超过阈值 " + percentText(http5xx.group(2));
        }
        Matcher p99 = HTTP_P99.matcher(raw);
        if (p99.find()) {
            return "接口 P99 响应时间 " + p99.group(1) + " 毫秒，超过阈值 " + p99.group(2) + " 毫秒";
        }
        Matcher pool = POOL.matcher(raw);
        if (pool.find()) {
            return "数据库连接池已满（" + pool.group(1) + "/" + pool.group(2) + "）";
        }
        Matcher redis = REDIS.matcher(raw);
        if (redis.find()) {
            return "Redis 内存占用 " + percentText(redis.group(1)) + "，超过阈值 " + percentText(redis.group(2));
        }
        return raw;
    }

    public static String typeLabel(String type) {
        String raw = type == null ? "" : type.trim();
        if (raw.isEmpty()) {
            return "其他异常";
        }
        return TYPE_LABELS.getOrDefault(raw, raw);
    }

    public static String statusLabel(Integer status) {
        if (status == null) {
            return "未知状态";
        }
        return STATUS_LABELS.getOrDefault(status, "未知状态");
    }

    /** 业务域中文名：系统类事件归「系统组件」；其余派生不出返回 null（不印 UNKNOWN 占位文案）。 */
    public static String domainLabel(String domain, String type) {
        if (domain != null && DOMAIN_LABELS.containsKey(domain)) {
            return DOMAIN_LABELS.get(domain);
        }
        String t = type == null ? "" : type;
        if (t.startsWith("SYSTEM_") || t.startsWith("HTTP_") || t.startsWith("DATASOURCE_")
                || t.startsWith("REDIS_")) {
            return "系统组件";
        }
        return null;
    }

    /**
     * 当前经手环节（替代负责人）：按事件状态、最新修复计划状态、最新诊断运行状态推导。
     * 入参均允许 null（旧行/无计划/无诊断）。
     */
    public static Map<String, Object> treatmentStage(Integer status, Integer planStatus, Integer latestRunStatus) {
        String code;
        String label;
        boolean needsMe;
        if (status != null && status == 6) {
            code = "CLOSED";
            label = "已关闭";
            needsMe = false;
        } else if (status != null && (status == 4 || status == 7)) {
            code = "AWAITING_CLOSE_CONFIRM";
            label = "待你确认关闭";
            needsMe = true;
        } else if (planStatus != null && planStatus == 3) {
            code = "AWAITING_APPROVAL";
            label = "诊断完成待你审批";
            needsMe = true;
        } else if (planStatus != null && (planStatus == 4 || planStatus == 5 || planStatus == 6)) {
            code = "REPAIRING";
            label = "修复执行中";
            needsMe = false;
        } else if (planStatus != null && planStatus == 7) {
            code = "AWAITING_CLOSE_CONFIRM";
            label = "待你确认关闭";
            needsMe = true;
        } else if (planStatus != null && (planStatus == 1 || planStatus == 2)) {
            code = "AWAITING_APPROVAL";
            label = "诊断完成待你审批";
            needsMe = true;
        } else if (planStatus != null && (planStatus == 8 || planStatus == 9 || planStatus == 10 || planStatus == 11)) {
            code = "MANUAL";
            label = "待人工处理";
            needsMe = true;
        } else if (status != null && (status == 5 || status == 3)) {
            code = "MANUAL";
            label = "待人工处理";
            needsMe = true;
        } else if (latestRunStatus != null && (latestRunStatus == 1 || latestRunStatus == 2 || latestRunStatus == 6)) {
            code = "DIAGNOSING";
            label = "系统诊断中";
            needsMe = false;
        } else if (latestRunStatus != null && (latestRunStatus == 4 || latestRunStatus == 5)) {
            code = "MANUAL";
            label = "待人工处理";
            needsMe = true;
        } else if (status != null && status == 2) {
            code = "DIAGNOSING";
            label = "系统诊断中";
            needsMe = false;
        } else {
            code = "PENDING_DIAGNOSIS";
            label = "待开始诊断";
            needsMe = false;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("treatment_stage", code);
        out.put("treatment_stage_label", label);
        out.put("needs_my_action", needsMe);
        return out;
    }

    public static String nextSuggestion(String stageCode) {
        if (stageCode == null) {
            return "发起整套诊断，让系统分析原因并起草修复计划";
        }
        switch (stageCode) {
            case "AWAITING_CLOSE_CONFIRM":
                return "确认处理结果后关闭事件";
            case "AWAITING_APPROVAL":
                return "到修复审批队列查看并审批这份修复计划";
            case "REPAIRING":
                return "等待修复执行完成，完成后确认是否需要关闭事件";
            case "MANUAL":
                return "查看诊断结论或计划结果，人工决定下一步";
            case "DIAGNOSING":
                return "等待诊断完成；如需补查某一侧证据，可发起定向调查";
            case "CLOSED":
                return "事件已关闭，无需处理";
            default:
                return "发起整套诊断，让系统分析原因并起草修复计划";
        }
    }

    public static String jobLabel(String jobId) {
        return JOB_LABELS.getOrDefault(jobId, "系统作业 " + jobId);
    }

    public static String reasonText(String reason) {
        Matcher m = CONSECUTIVE_FAILURES.matcher(reason);
        if (m.matches()) {
            return "连续失败 " + m.group(1) + " 次";
        }
        switch (reason) {
            case "stale":
                return "已停摆";
            case "missing":
                return "没有心跳";
            case "unavailable":
                return "暂时不可用";
            case "over_limit":
                return "超出上限";
            case "failed":
                return "有失败待重试";
            case "healthy":
                return "正常";
            default:
                return "";
        }
    }

    private static String percentText(String raw) {
        try {
            BigDecimal value = new BigDecimal(raw).multiply(new BigDecimal("100"))
                    .setScale(1, java.math.RoundingMode.HALF_UP);
            return value.toPlainString() + "%";
        } catch (RuntimeException e) {
            return raw;
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Integer asInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt((String) value);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer asIntNullable(Object value) {
        return asInt(value);
    }
}
