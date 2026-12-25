package com.dev.mall.admin.ops.common;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 运维读面的纯函数（F-P3-FIX-3 从接口类搬到 {@code com.dev.mall.ops}）。
 *
 * <p>这些函数原先留在接口类里，业务类反向引用它们，形成 {@code ops → controller} 的包依赖（台账 F3-R07）。
 * 现在函数本体住在本类，接口类只保留同名的 {@code public static} 委托，测试与外部调用点行号不变。
 *
 * <p>本类不依赖 Spring、不读数据库、不写日志，只做形状归一和消息拼装。
 */
public final class OpsViewNormals {

    /** trace 瀑布允许的 kind 白名单。 */
    private static final Set<String> SPAN_KINDS = Set.of("ORDER", "AGENT_RUN", "REPAIR_PLAN");

    private OpsViewNormals() {
    }

    /** kind 白名单归一（大小写不敏感）；不在表内返回 null（调用方 400）。 */
    public static String normalizeSpanKind(String kind) {
        if (kind == null) {
            return null;
        }
        String normalized = kind.trim().toUpperCase();
        return SPAN_KINDS.contains(normalized) ? normalized : null;
    }

    /** 瀑布行整形：追加 duration_seconds（end−start 秒，任一端 NULL ⇒ null），其余逐字段透传。 */
    public static List<Map<String, Object>> shapeWaterfall(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> span = new LinkedHashMap<>();
            span.put("span_name", row.get("span_name"));
            span.put("span_index", row.get("span_index"));
            span.put("parent_span_id", row.get("parent_span_id"));
            span.put("start_time", row.get("start_time"));
            span.put("end_time", row.get("end_time"));
            span.put("duration_seconds", durationSeconds(row.get("start_time"), row.get("end_time")));
            span.put("status", row.get("status"));
            span.put("source_ref", row.get("source_ref"));
            span.put("derived_at", row.get("derived_at"));
            out.add(span);
        }
        return out;
    }

    /** 按状态计数（PENDING/OK/SKIPPED/MISSING/FAILED 只出现非零键）。 */
    public static Map<String, Integer> statusSummary(List<Map<String, Object>> rows) {
        Map<String, Integer> summary = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String status = String.valueOf(row.get("status"));
            summary.merge(status, 1, Integer::sum);
        }
        return summary;
    }

    /** end−start 的秒数（BigDecimal 定标 3 位毫秒，无浮点尾数）；任一端 NULL 返回 null（缺段不编 0）。 */
    public static BigDecimal durationSeconds(Object start, Object end) {
        Long from = epochMillis(start);
        Long to = epochMillis(end);
        return (from == null || to == null) ? null : BigDecimal.valueOf(to - from, 3);
    }

    /**
     * 时间值统一取毫秒：MySQL Connector/J 8 对 DATETIME 的 {@code getObject} 回 {@link java.time.LocalDateTime}
     * （TIMESTAMP 回 {@link Timestamp}），两型都接——instanceof 只认 Timestamp 会让 duration 恒 null
     * （OpsTraceSpanWaterfallIT 首跑现证）。认不出的型回 null（不猜）。
     */
    private static Long epochMillis(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.getTime();
        }
        if (value instanceof java.time.LocalDateTime ldt) {
            return Timestamp.valueOf(ldt).getTime();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant().toEpochMilli();
        }
        return null;
    }

    /**
     * 把 source_type（1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT）转成稳定的 kind 名称；
     * 未登记的值返回 null。
     */
    public static String kindOf(Object sourceType) {
        if (!(sourceType instanceof Number)) {
            return null;
        }
        switch (((Number) sourceType).intValue()) {
            case 1:
                return "db_snapshot";
            case 2:
                return "external_api";
            case 3:
                return "rag";
            case 4:
                return "audit";
            default:
                return null;
        }
    }

    /**
     * 组装“过程返回未登记结果码”时的错误消息：上面各分支已拦下所有已知结果码，走到这里的都是契约外的新码或缺码。
     *
     * <p>消息格式为“结果码：说明”，把语义结果码放在冒号前。前端约定按冒号切分、取第一段作为机器码，
     * 这样对所有结果码都成立，不需要为 WRITE_FAILED 单独取第二段。结果码缺失（null 或空）时没有具体码可用，
     * 退回 WRITE_FAILED，第一段仍是机器码。冒号使用全角，与既有消息保持一致。
     */
    public static String cancelUnmappedResultMessage(String resultCode, String reason) {
        String head = (resultCode == null || resultCode.isEmpty()) ? "WRITE_FAILED" : resultCode;
        String detail = (reason == null || reason.isEmpty())
                ? "ops_request_cancel 返回未登记结果" : reason;
        return head + "：" + detail;
    }

    /**
     * 把 {@code verify_result} 中历史遗留的字符串 pass 值规范成布尔，供读接口返回。
     *
     * <p>存储形状是 {@code [{invariant_id, pass:"pass"|"fail", actual}]}，而读接口约定 {@code pass}
     * 是布尔值：前端把字符串 {@code "fail"} 当作真值，会把校验未通过渲染成通过，因此逐条转换。
     *
     * <p>只改读取侧：原始列 {@code verify_result} 仍原样返回供诊断，写入方和历史记录都不动，
     * 以免影响验证器和已有执行记录。
     */
    public static Object normalizeVerifyResult(Object parsed) {
        if (parsed instanceof JSONArray) {
            for (Object item : (JSONArray) parsed) {
                if (item instanceof JSONObject) {
                    JSONObject obj = (JSONObject) item;
                    Object raw = obj.get("pass");
                    if (raw != null && !(raw instanceof Boolean)) {
                        obj.set("pass", "pass".equalsIgnoreCase(String.valueOf(raw)));
                    }
                }
            }
        }
        return parsed;
    }
}
