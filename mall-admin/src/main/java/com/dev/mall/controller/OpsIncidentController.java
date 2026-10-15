package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 异常事件的**只读** GET 群（04 §A2；F2 事件线消费）。
 *
 * <p>五个口：列表（筛选 + 分页）/ 详情（主卡 + 最新计划/诊断摘要）/ 证据 / 诊断 / 审计。
 * 写口（人工报障/备注/关单）不在本批（卡 M3 只交付只读面）；⛔ 本类无任何 INSERT/UPDATE。
 *
 * <p>ops_* 表无 MBG 映射 ⇒ 裸 JDBC 只读（值一律走占位符；WHERE 片段是静态字符串）。
 * 整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭 ⇒ 路由不注册（404 语义）。
 */
@Controller
@Hidden
@Tag(name = "OpsIncidentController", description = "MallOps 异常事件只读接口")
@RequestMapping("/ops/incidents")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsIncidentController {

    private static final IErrorCode INCIDENT_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_NOT_FOUND";
        }
    };

    @Autowired
    private DataSource dataSource;

    /** 事件列表：按状态/严重度/类型/关键字筛选 + 分页（pageSize 上界由统一守卫拦在 100） */
    @Operation(summary = "异常事件列表（筛选 + 分页）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> list(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "severity", required = false) Integer severity,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (status != null) {
            where.append(" AND i.status = ?");
            args.add(status);
        }
        if (severity != null) {
            where.append(" AND i.severity = ?");
            args.add(severity);
        }
        if (type != null && !type.isEmpty()) {
            where.append(" AND i.type = ?");
            args.add(type);
        }
        if (keyword != null && !keyword.isEmpty()) {
            where.append(" AND (i.incident_no LIKE ? OR i.order_sn LIKE ? OR i.title LIKE ?)");
            String like = "%" + keyword + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        try {
            Long total = jdbcScalar("SELECT COUNT(*) FROM ops_incident i" + where, args);
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(pageSize);
            pageArgs.add((pageNum - 1) * pageSize);
            List<Map<String, Object>> rows = jdbcQuery(
                    "SELECT i.incident_no, i.type, i.severity, i.status, i.title, i.order_sn,"
                            + " i.detected_at, i.last_seen_at, i.detect_count,"
                            + " (SELECT p.status FROM ops_repair_plan p WHERE p.incident_id = i.id"
                            + "  AND p.plan_active IS NOT NULL ORDER BY p.id DESC LIMIT 1) AS plan_status"
                            + " FROM ops_incident i" + where + " ORDER BY i.id DESC LIMIT ? OFFSET ?",
                    pageArgs);
            CommonPage<Map<String, Object>> page = new CommonPage<>();
            page.setPageNum(pageNum);
            page.setPageSize(pageSize);
            page.setTotal(total == null ? 0L : total);
            page.setTotalPage((int) Math.ceil((total == null ? 0L : total) / (double) pageSize));
            page.setList(rows);
            return CommonResult.success(page);
        } catch (SQLException e) {
            return CommonResult.failed("READ_FAILED：" + e.getMessage());
        }
    }

    /** 详情：主卡 + 最新一版计划摘要 + 最新一次诊断摘要 */
    @Operation(summary = "异常事件详情（主卡 + 最新计划/诊断摘要）")
    @RequestMapping(value = "/{incidentNo}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> detail(@PathVariable("incidentNo") String incidentNo) {
        try {
            Map<String, Object> incident = jdbcOne("SELECT * FROM ops_incident WHERE incident_no = ?",
                    incidentNo);
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            Long incidentId = ((Number) incident.get("id")).longValue();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("incident", incident);
            data.put("latest_plan", jdbcOne("SELECT id, version, action, risk_level, status,"
                    + " approval_eligible, reason, create_time FROM ops_repair_plan WHERE incident_id = ?"
                    + " ORDER BY id DESC LIMIT 1", incidentId));
            data.put("latest_diagnosis", jdbcOne("SELECT id, status, create_time, finished_at"
                    + " FROM ops_diagnosis_run WHERE incident_id = ? ORDER BY id DESC LIMIT 1", incidentId));
            return CommonResult.success(data);
        } catch (SQLException e) {
            return CommonResult.failed("READ_FAILED：" + e.getMessage());
        }
    }

    /** 证据列表（payload 全量） */
    @Operation(summary = "事件证据列表")
    @RequestMapping(value = "/{incidentNo}/evidence", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> evidence(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT e.id, e.source_type, e.reference_id, e.payload,"
                + " e.observed_at, e.collected_by FROM ops_incident_evidence e WHERE e.incident_id = ?"
                + " ORDER BY e.id ASC");
    }

    /** 诊断运行列表 */
    @Operation(summary = "事件诊断运行列表")
    @RequestMapping(value = "/{incidentNo}/diagnoses", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> diagnoses(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT r.id, r.status, r.create_time, r.finished_at,"
                + " r.model_version FROM ops_diagnosis_run r WHERE r.incident_id = ? ORDER BY r.id ASC");
    }

    /** 审计轨迹（只增不改的 ops_audit_event 流） */
    @Operation(summary = "事件审计轨迹")
    @RequestMapping(value = "/{incidentNo}/audit", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> audit(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT a.id, a.actor, a.action, a.before_state, a.after_state,"
                + " a.detail, a.create_time FROM ops_audit_event a WHERE a.incident_id = ?"
                + " ORDER BY a.id ASC");
    }

    private CommonResult<List<Map<String, Object>>> scoped(String incidentNo, String sql) {
        try {
            Map<String, Object> incident = jdbcOne("SELECT id FROM ops_incident WHERE incident_no = ?",
                    incidentNo);
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            return CommonResult.success(jdbcQuery(sql, ((Number) incident.get("id")).longValue()));
        } catch (SQLException e) {
            return CommonResult.failed("READ_FAILED：" + e.getMessage());
        }
    }

    /** ops_* 表的裸 JDBC 只读查询（列名→小写键的 Map 行） */
    private List<Map<String, Object>> jdbcQuery(String sql, List<Object> args) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                List<Map<String, Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i).toLowerCase(), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    private List<Map<String, Object>> jdbcQuery(String sql, Object... args) throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        return jdbcQuery(sql, list);
    }

    private Map<String, Object> jdbcOne(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long jdbcScalar(String sql, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    private void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            ps.setObject(i + 1, args.get(i));
        }
    }
}
