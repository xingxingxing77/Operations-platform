package com.dev.mall.service;

import com.dev.mall.dto.AiQueryParam;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A6.1 的四道结构闸门里的<b>三道</b>（①白名单 / ③LIMIT / ④脱敏黑名单），纯函数、无 Spring 依赖。
 * 第②道「只读账号」在执行层（{@code ReadOnlyQueryExecutor}），因为它要真去建连接。
 *
 * <p>🔴 <b>为什么把白名单做成可注入的参数</b>：视图→列 的映射是常量，若 {@link #check} 只认常量，
 * 那么判据「脱敏黑名单有牙」就<b>恒真</b>—— 白名单里根本没有敏感列，第④道永远不会触发。
 * 所以留一个 {@link #check(AiQueryParam, Map)} 重载，让判据能喂一份<b>被塞了敏感列的名单</b>去证它有牙。
 *
 * <p>求值顺序（决定结构化体里 {@code rejectedGate} 报哪个号）：
 * <ol>
 *   <li>参数本身不合法 ⇒ 1</li>
 *   <li>第④道：所有被引用到的列名先过脱敏黑名单 ⇒ 4（<b>故意排在白名单之前</b>，它是一道与白名单
 *       是否被维护正确<b>无关</b>的地板：将来谁往白名单里加了一个带 {@code member}/{@code phone}
 *       的列，这道仍会挡住）</li>
 *   <li>第①道：{@code view} 在白名单内、且列/过滤列/排序列都 ⊆ 该视图暴露列 ⇒ 1</li>
 *   <li>第③道：{@code limit} 必填、≥1、≤{@link #MAX_LIMIT}（超上界<b>拒</b>而不是截断 —— 截断会让
 *       调用方以为拿到的是全量）⇒ 3</li>
 * </ol>
 */
public final class AiQueryGate {

    /** 单次 AI 查询的行数上界（闸门③）。 */
    public static final int MAX_LIMIT = 200;

    /** 语句超时秒数（闸门③的另一半，由 {@code ReadOnlyQueryExecutor} 施加）。 */
    public static final int QUERY_TIMEOUT_SECONDS = 5;

    /**
     * 脱敏黑名单（闸门④）：列名含这些子串即拒。
     * 🔴 与 {@code document/sql/upgrade-t57.sql} §3.3 的 SQL LIKE 名单<b>逐字同集</b>
     * （member / phone / nick / password / icon / ip / content），改一边必须改另一边。
     */
    private static final String[] SENSITIVE_TOKENS = {
            "member", "phone", "nick", "password", "icon", "ip", "content"
    };

    /** {@code filters[].op} 的封闭枚举 —— 没有自由表达式、没有嵌套、没有函数。 */
    public static final Set<String> OPS =
            Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
                    "eq", "ne", "lt", "le", "gt", "ge", "like", "in")));

    /**
     * 白名单：视图 → 暴露列。逐条对着 {@code document/sql/upgrade-t57.sql} §2 的两片视图抄，
     * 改视图要回来改这里（⛔ 扩视图 = DDL，归用户/DBA）。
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

    /** 白名单的只读视图（给判据/留痕用）。 */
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
     * @param views 允许用它注入一份被改过的白名单，只为让「闸门④有牙」这条判据可证伪
     * @return {@link Decision#gate} == 0 表示放行；否则是被哪一道拒的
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

        // 第④道：脱敏黑名单（独立于白名单是否被维护正确）
        for (String col : referenced) {
            String hit = sensitiveToken(col);
            if (hit != null) {
                return Decision.reject(4, "列名命中脱敏黑名单（" + hit + "）：" + col);
            }
        }

        // 第①道：视图与列白名单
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

        // 第③道：LIMIT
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

        /** 0 = 放行；1/3/4 = 被第几道拒（2 由执行层给）。 */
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
