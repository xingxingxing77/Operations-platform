package com.dev.mall.admin.ai.service;

import com.dev.mall.admin.ai.dto.AiQueryParam;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * AI 查询的结构校验闸门：白名单、LIMIT 上界、脱敏黑名单这三道（纯函数、无 Spring 依赖）。
 * 另一道「只读账号」在执行层（{@code ReadOnlyQueryExecutor}），因为它要真正建立数据库连接。
 *
 * <p>为什么把白名单做成可注入的参数：视图到列的映射是常量，若 {@link #check} 只认常量，
 * 那么脱敏黑名单这道闸在测试里永远无法触发——白名单里根本没有敏感列。
 * 因此提供 {@link #check(AiQueryParam, Map)} 重载，测试可以传入一份被塞了敏感列的名单，
 * 验证黑名单确实会拦截。
 *
 * <p>求值顺序（决定被拒时 {@code Decision.gate} 返回哪个闸门的编号）：
 * <ol>
 *   <li>参数本身不合法，返回 1</li>
 *   <li>脱敏黑名单：所有被引用到的列名先过黑名单，命中返回 4（故意排在白名单之前，与白名单
 *       是否维护正确无关：将来谁往白名单里加了一个带 {@code member}/{@code phone}
 *       的列，这道仍会挡住）</li>
 *   <li>白名单：{@code view} 在名单内、且列/过滤列/排序列都属于该视图暴露的列，否则返回 1</li>
 *   <li>LIMIT：{@code limit} 必填、≥1、≤{@link #MAX_LIMIT}（超上界直接拒绝而不是截断，截断会让
 *       调用方误以为拿到的是全量），否则返回 3</li>
 * </ol>
 */
public final class AiQueryGate {

    /** 单次 AI 查询的行数上界，超限时 gate 返回 3。 */
    public static final int MAX_LIMIT = 200;

    /** 查询语句超时秒数，由 {@code ReadOnlyQueryExecutor} 在执行时施加。 */
    public static final int QUERY_TIMEOUT_SECONDS = 5;

    /**
     * 脱敏黑名单：列名含这些子串即拒（gate 返回 4）。
     * 与 {@code document/sql/upgrade-t57.sql} 里的 SQL LIKE 名单是同一组子串
     * （member / phone / nick / password / icon / ip / content），改一边必须同步改另一边。
     */
    private static final String[] SENSITIVE_TOKENS = {
            "member", "phone", "nick", "password", "icon", "ip", "content"
    };

    /** {@code filters[].op} 的封闭枚举 —— 没有自由表达式、没有嵌套、没有函数。 */
    public static final Set<String> OPS =
            Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
                    "eq", "ne", "lt", "le", "gt", "ge", "like", "in")));

    /**
     * 白名单：视图 → 暴露列。逐条对应 {@code document/sql/upgrade-t57.sql} 中定义的两个数据库视图，
     * 改视图必须同步改这里（扩视图属于 DDL 变更，需要走数据库变更流程，不在代码里顺手做）。
     */
    private static final Map<String, Set<String>> VIEW_COLUMNS;

    static {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        m.put("v_ai_product_overview", setOf(
                "product_id", "product_name", "sub_title", "price",
                "promotion_price", "stock", "sale", "publish_status"));
        m.put("v_ai_comment_aspect", setOf(
                "product_id", "aspect", "positive_count", "negative_count",
                "sample_count", "update_time"));
        VIEW_COLUMNS = Collections.unmodifiableMap(m);
    }

    private AiQueryGate() {
    }

    private static Set<String> setOf(String... cols) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(List.of(cols)));
    }

    /** 白名单的只读视图，供测试断言与排查使用。 */
    public static Map<String, Set<String>> views() {
        return VIEW_COLUMNS;
    }

    /** 按生产白名单求值。 */
    public static Decision check(AiQueryParam param) {
        return check(param, VIEW_COLUMNS);
    }

    /**
     * 求值。
     *
     * @param views 允许注入一份修改过的白名单，供测试验证脱敏黑名单确实能拦截敏感列
     * @return {@link Decision#gate} == 0 表示放行；否则是被哪一道闸拒绝的
     */
    public static Decision check(AiQueryParam param, Map<String, Set<String>> views) {
        if (param == null) {
            return Decision.reject(1, "查询对象为空");
        }
        List<String> referenced = new java.util.ArrayList<>();
        if (param.getColumns() != null) {
            referenced.addAll(param.getColumns());
        }
        if (param.getFilters() != null) {
            for (AiQueryParam.Filter f : param.getFilters()) {
                if (f != null) {
                    referenced.add(f.getCol());
                }
            }
        }
        if (param.getOrderBy() != null) {
            for (AiQueryParam.OrderBy o : param.getOrderBy()) {
                if (o != null) {
                    referenced.add(o.getCol());
                }
            }
        }

        // 脱敏黑名单：与白名单是否维护正确无关，先于白名单检查
        for (String col : referenced) {
            String hit = sensitiveToken(col);
            if (hit != null) {
                return Decision.reject(4, "列名命中脱敏黑名单（" + hit + "）：" + col);
            }
        }

        // 视图与列白名单
        Set<String> allowed = param.getView() == null ? null : views.get(param.getView());
        if (allowed == null) {
            return Decision.reject(1, "view 不在白名单：" + param.getView());
        }
        if (param.getColumns() == null || param.getColumns().isEmpty()) {
            return Decision.reject(1, "columns 必填");
        }
        for (String col : referenced) {
            if (col == null || !allowed.contains(col)) {
                return Decision.reject(1, "列不在该视图白名单：" + col);
            }
        }

        // 过滤条件：运算符与取值形态
        if (param.getFilters() != null) {
            for (AiQueryParam.Filter f : param.getFilters()) {
                if (f == null || f.getOp() == null) {
                    return Decision.reject(1, "filters[].op 必填");
                }
                String op = f.getOp().toLowerCase(Locale.ROOT);
                if (!OPS.contains(op)) {
                    return Decision.reject(1, "filters[].op 不在枚举内：" + f.getOp());
                }
                if ("in".equals(op)) {
                    if (!(f.getValue() instanceof List) || ((List<?>) f.getValue()).isEmpty()) {
                        return Decision.reject(1, "op=in 的 value 必须是非空数组");
                    }
                } else if (f.getValue() == null) {
                    return Decision.reject(1, "filters[].value 必填");
                }
            }
        }

        // 排序键
        if (param.getOrderBy() != null) {
            for (AiQueryParam.OrderBy o : param.getOrderBy()) {
                if (o == null || o.getDir() == null) {
                    return Decision.reject(1, "orderBy[].dir 必填");
                }
                String dir = o.getDir().toLowerCase(Locale.ROOT);
                if (!"asc".equals(dir) && !"desc".equals(dir)) {
                    return Decision.reject(1, "orderBy[].dir 只许 asc/desc：" + o.getDir());
                }
            }
        }

        // LIMIT 行数上界
        Integer limit = param.getLimit();
        if (limit == null) {
            return Decision.reject(3, "limit 必填");
        }
        if (limit < 1) {
            return Decision.reject(3, "limit 必须 ≥ 1，收到 " + limit);
        }
        if (limit > MAX_LIMIT) {
            return Decision.reject(3, "limit 上界 " + MAX_LIMIT + "，收到 " + limit);
        }

        return Decision.pass();
    }

    /** 列名命中脱敏黑名单则回那个子串，否则 null。 */
    private static String sensitiveToken(String col) {
        if (col == null) {
            return null;
        }
        String lower = col.toLowerCase(Locale.ROOT);
        for (String token : SENSITIVE_TOKENS) {
            if (lower.contains(token)) {
                return token;
            }
        }
        return null;
    }

    /** 闸门判定结果。 */
    public static final class Decision {

        private final int gate;
        private final String reason;

        private Decision(int gate, String reason) {
            this.gate = gate;
            this.reason = reason;
        }

        static Decision pass() {
            return new Decision(0, "ok");
        }

        static Decision reject(int gate, String reason) {
            return new Decision(gate, reason);
        }

        /** 0 = 放行；1/3/4 = 被哪道闸拒绝（2 由执行层的只读账号检查给出）。 */
        public int getGate() {
            return gate;
        }

        public String getReason() {
            return reason;
        }

        public boolean passed() {
            return gate == 0;
        }
    }
}
