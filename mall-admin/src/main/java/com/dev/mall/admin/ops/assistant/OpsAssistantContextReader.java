package com.dev.mall.admin.ops.assistant;

import com.dev.mall.admin.ops.repair.OpsRepairPlanRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisRepository;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * X-P2 只读运维助手的上下文读取器。
 *
 * <p>只做读口：计划详情/事件摘要/诊断运行的存在性与摘要字段来自既有 repository 的只读 SQL；
 * 不复用带写方法的业务类，也不新增任何查询条件或表。诊断运行只装配上下文快照需要的字段，
 * 找不到对象时返回 {@code null}，SQL 失败统一抛 {@link ReadFailure} 供控制器映射 503。
 */
@Service
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsAssistantContextReader {

    private final DataSource dataSource;
    private final OpsRepairPlanRepository planRepository;
    private final OpsIncidentRepository incidentRepository;
    private final OpsDiagnosisRepository diagnosisRepository;

    public OpsAssistantContextReader(DataSource dataSource,
                                     OpsRepairPlanRepository planRepository,
                                     OpsIncidentRepository incidentRepository,
                                     OpsDiagnosisRepository diagnosisRepository) {
        this.dataSource = dataSource;
        this.planRepository = planRepository;
        this.incidentRepository = incidentRepository;
        this.diagnosisRepository = diagnosisRepository;
    }

    /** 计划详情读取：计划本体 + 事件/执行/命令摘要字段 + 状态轨迹；不存在返回 null。 */
    public Map<String, Object> readPlan(long planId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> plan = planRepository.readPlanRow(c, planId);
            if (plan == null) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("plan", plan);
            Map<String, Object> center = planRepository.readPlanCenterRow(c, planId);
            if (center != null) {
                out.putAll(center);
            }
            out.put("status_history", planRepository.planStatusHistory(c, planId));
            return out;
        } catch (SQLException e) {
            throw new ReadFailure(e);
        }
    }

    /** 事件详情读取：事件本体 + 最新计划/最新诊断摘要；不存在返回 null。 */
    public Map<String, Object> readIncident(String incidentNo) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = incidentRepository.incidentWithDomain(c, incidentNo);
            if (incident == null) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("incident", incident);
            Object idObj = incident.get("id");
            if (idObj instanceof Number n) {
                long incidentId = n.longValue();
                out.put("latest_plan", incidentRepository.latestPlan(c, incidentId));
                out.put("latest_diagnosis", incidentRepository.latestDiagnosis(c, incidentId));
            }
            return out;
        } catch (SQLException e) {
            throw new ReadFailure(e);
        }
    }

    /** 诊断运行读取：只取上下文中会脱敏裁剪的字段；不存在返回 null。 */
    public Map<String, Object> readDiagnosis(long runId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> run = diagnosisRepository.runById(c, runId);
            if (run == null) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            copy(run, out, "status", "hypotheses", "missing_evidence", "diagnosis", "step_trace",
                    "model_version", "create_time", "finished_at", "terminal_reason");
            out.put("run_id", run.get("id"));
            return out;
        } catch (SQLException e) {
            throw new ReadFailure(e);
        }
    }

    private static void copy(Map<String, Object> src, Map<String, Object> dst, String... keys) {
        for (String key : keys) {
            if (src.containsKey(key)) {
                dst.put(key, src.get(key));
            }
        }
    }

    /** 读库失败：控制器转固定 503，不把 SQL 异常原文回给调用方。 */
    public static class ReadFailure extends RuntimeException {
        public ReadFailure(Throwable cause) {
            super(cause);
        }
    }
}
