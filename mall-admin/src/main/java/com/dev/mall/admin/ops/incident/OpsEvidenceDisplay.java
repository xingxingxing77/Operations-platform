package com.dev.mall.admin.ops.incident;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 证据读口的展示投影单点（Q-P2）：保留裸列（source_type/reference_id/payload/observed_at/collected_by），
 * 追加人话摘要 {@code summary}、友好来源/类型名与事实时间；只在字段确实存在时陈述，不补造证据。
 */
public final class OpsEvidenceDisplay {

    private OpsEvidenceDisplay() {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<Integer, String> SOURCE_LABELS = Map.of(
            1, "数据库快照", 2, "外部接口", 3, "知识库", 4, "系统健康巡检");
    private static final Map<Integer, String> KIND_LABELS = Map.of(
            1, "数据库读数", 2, "外部接口读数", 3, "知识库资料", 4, "系统巡检记录");
    private static final Pattern CONSECUTIVE_FAILURES = Pattern.compile("^consecutive_failures_(\\d+)$");
    private static final Pattern TIME = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}:\\d{2}:\\d{2})");

    /** 对一行证据（Map）就地追加展示字段。 */
    public static void decorate(Map<String, Object> row) {
        if (row == null) {
            return;
        }
        Integer sourceType = asInt(row.get("source_type"));
        String reference = row.get("reference_id") == null ? null : String.valueOf(row.get("reference_id"));
        String source = sourceLabel(sourceType, reference);
        if (source != null) {
            row.put("source_label", source);
        }
        String kind = sourceType == null ? null : KIND_LABELS.get(sourceType);
        if (kind != null) {
            row.put("kind_label", kind);
        }
        Object observed = row.get("observed_at");
        if (observed != null) {
            row.put("fact_at", String.valueOf(observed));
        }
        String summary = summaryFromPayload(row.get("payload"));
        if (summary != null && !summary.isEmpty()) {
            row.put("summary", summary);
        }
    }

    public static String summaryFromPayload(Object rawPayload) {
        Object parsed = rawPayload;
        if (rawPayload instanceof String) {
            String text = ((String) rawPayload).trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                parsed = MAPPER.readValue(text, Map.class);
            } catch (Exception e) {
                return null;
            }
        }
        if (!(parsed instanceof Map)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) parsed;
        Object direct = payload.get("summary");
        if (direct instanceof String && !((String) direct).trim().isEmpty()) {
            return ((String) direct).trim();
        }
        return systemHealthSummary(payload);
    }

    /** 旧数据没有 summary 时，按 system-health 已知键做保守翻译（与前端兜底同一口径）。 */
    public static String systemHealthSummary(Map<String, Object> payload) {
        Object jobObj = payload.get("job_id");
        if (!(jobObj instanceof String) || ((String) jobObj).trim().isEmpty()) {
            return null;
        }
        String jobId = ((String) jobObj).trim();
        String job = OpsIncidentDisplay.jobLabel(jobId);
        StringBuilder out = new StringBuilder();
        Object reasonObj = payload.get("reason");
        String reason = reasonObj == null ? "" : String.valueOf(reasonObj);
        String reasonText = reason.isEmpty() ? "" : OpsIncidentDisplay.reasonText(reason);
        Object failuresObj = payload.get("consecutive_failures");
        Integer failures = asInt(failuresObj);
        if (!reasonText.isEmpty()) {
            out.append(job).append(reasonText);
        } else if (failures != null && failures > 0) {
            out.append(job).append("连续失败 ").append(failures).append(" 次");
        } else {
            Object statusObj = payload.get("status");
            out.append(job).append("状态：").append(statusObj == null ? "未知" : String.valueOf(statusObj));
        }
        Object lastSuccess = payload.get("last_success_at");
        if (lastSuccess != null && !String.valueOf(lastSuccess).isEmpty()) {
            out.append("；最后一次成功 ").append(shortTime(String.valueOf(lastSuccess)));
        }
        Object errorCode = payload.get("error_code");
        if (errorCode != null && !String.valueOf(errorCode).isEmpty()) {
            String rawCode = String.valueOf(errorCode);
            out.append("；报错：").append(errorText(rawCode)).append("（").append(rawCode).append("）");
        }
        Object heartbeat = payload.get("last_heartbeat_at");
        if (heartbeat != null && !String.valueOf(heartbeat).isEmpty()) {
            out.append("；最近心跳 ").append(shortTime(String.valueOf(heartbeat)));
        }
        return out.toString();
    }

    private static String sourceLabel(Integer sourceType, String reference) {
        if (reference != null && reference.startsWith("system-health:")) {
            return "系统健康巡检";
        }
        if (sourceType == null) {
            return null;
        }
        return SOURCE_LABELS.get(sourceType);
    }

    private static String errorText(String code) {
        if ("unreachable".equals(code)) {
            return "连不上";
        }
        if ("timeout".equals(code)) {
            return "超时";
        }
        if (code.startsWith("http-")) {
            return "HTTP " + code.substring(5);
        }
        return code;
    }

    private static String shortTime(String raw) {
        Matcher m = TIME.matcher(raw);
        if (m.find()) {
            return m.group(2) + "-" + m.group(3) + " " + m.group(4);
        }
        return raw;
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

}
