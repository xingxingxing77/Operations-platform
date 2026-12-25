package com.dev.mall.admin.ai.service;

import com.dev.mall.admin.ai.dto.AiQueryParam;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AI 自然语言查询的只读执行器：只用只读账号执行，并对语句施加超时限制（与 {@link AiQueryGate} 的校验半边配套）。
 *
 * <p><b>为什么不为只读账号单独声明第二个 {@code DataSource} bean</b>：Spring Boot 一旦发现容器里
 * 已有 {@code DataSource}，会整体退回数据源自动装配，而本项目两个模块都是 Druid 单数据源、
 * 没有多数据源先例 —— 为一个低频 AI 端点去动主数据源的装配，风险与收益不成比例。
 * 这里直接用 {@link DriverManager} 按需开一条<b>短连接</b>，用完即关，完全不经过主数据源。
 *
 * <p><b>缺配置时的行为是 fail-loud、不是回落主账号</b>：没配只读账号时 {@link #configured()} 为假，
 * 调用方按「未配置只读账号」拒绝请求并留痕。绝不拿主账号顶上去凑可用，否则只读这道防线等于不存在。
 *
 * <p>连接上还额外施加两道与账号无关的护栏：{@code setReadOnly(true)}（驱动层拒绝写）与
 * {@code setQueryTimeout(5)}（语句超时）。
 */
@Component
public class ReadOnlyQueryExecutor {

    @Value("${mall.ai.query.readonly-url:}")
    private String url;

    @Value("${mall.ai.query.readonly-username:}")
    private String username;

    @Value("${mall.ai.query.readonly-password:}")
    private String password;

    /** 只读账号是否已配置（未配置时由调用方拒绝请求，不回落到主账号）。 */
    public boolean configured() {
        return !isBlank(url) && !isBlank(username);
    }

    /**
     * 执行一条已通过 {@link AiQueryGate} 校验的只读查询。
     *
     * @throws SQLException 连接/执行失败；超时在这里表现为 {@code SQLTimeoutException}（SQLException 子类）
     */
    public List<Map<String, Object>> execute(AiQueryParam param) throws SQLException {
        String sql = buildSql(param);
        try (Connection conn = DriverManager.getConnection(url, username, password)) {
            conn.setReadOnly(true);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setQueryTimeout(AiQueryGate.QUERY_TIMEOUT_SECONDS);
                ps.setMaxRows(AiQueryGate.MAX_LIMIT);
                bindValues(ps, param);
                try (ResultSet rs = ps.executeQuery()) {
                    return readRows(rs);
                }
            }
        }
    }

    /**
     * 拼 SQL。列名/视图名/运算符只可能来自白名单（调用方已过 {@link AiQueryGate}），
     * 值一律用 {@code ?} 绑定，因此这里不需要、也不应做任何转义。
     */
    static String buildSql(AiQueryParam param) {
        StringBuilder sb = new StringBuilder("SELECT ");
        sb.append(String.join(", ", param.getColumns()));
        sb.append(" FROM ").append(param.getView());
        if (param.getFilters() != null && !param.getFilters().isEmpty()) {
            sb.append(" WHERE ");
            for (int i = 0; i < param.getFilters().size(); i++) {
                AiQueryParam.Filter f = param.getFilters().get(i);
                if (i > 0) {
                    sb.append(" AND ");
                }
                sb.append(f.getCol()).append(' ').append(sqlOp(f.getOp()));
                if ("in".equals(f.getOp().toLowerCase(Locale.ROOT))) {
                    int n = ((List<?>) f.getValue()).size();
                    sb.append(" (").append("?,".repeat(n - 1)).append("?)");
                } else {
                    sb.append(" ?");
                }
            }
        }
        if (param.getOrderBy() != null && !param.getOrderBy().isEmpty()) {
            sb.append(" ORDER BY ");
            for (int i = 0; i < param.getOrderBy().size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                AiQueryParam.OrderBy o = param.getOrderBy().get(i);
                sb.append(o.getCol()).append(' ').append(o.getDir().toUpperCase(Locale.ROOT));
            }
        }
        sb.append(" LIMIT ").append(param.getLimit());
        return sb.toString();
    }

    private static String sqlOp(String op) {
        switch (op.toLowerCase(Locale.ROOT)) {
            case "eq":
                return "=";
            case "ne":
                return "<>";
            case "lt":
                return "<";
            case "le":
                return "<=";
            case "gt":
                return ">";
            case "ge":
                return ">=";
            case "like":
                return "LIKE";
            case "in":
                return "IN";
            default:
                // 正常流程到不了这里：op 已经过白名单枚举校验
                throw new IllegalArgumentException("unsupported op: " + op);
        }
    }

    private static void bindValues(PreparedStatement ps, AiQueryParam param) throws SQLException {
        int idx = 1;
        if (param.getFilters() == null) {
            return;
        }
        for (AiQueryParam.Filter f : param.getFilters()) {
            if ("in".equals(f.getOp().toLowerCase(Locale.ROOT))) {
                for (Object v : (List<?>) f.getValue()) {
                    ps.setObject(idx++, v);
                }
            } else {
                ps.setObject(idx++, f.getValue());
            }
        }
    }

    private static List<Map<String, Object>> readRows(ResultSet rs) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= n; i++) {
                row.put(md.getColumnLabel(i), rs.getObject(i));
            }
            rows.add(row);
        }
        return rows;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
