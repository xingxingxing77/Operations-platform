package com.dev.mall.admin.ai.service;

import com.dev.mall.admin.ai.dto.AiQueryParam;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AiQueryGate} 四道结构闸门中三道的单测：第 1 道视图/列白名单、第 3 道 LIMIT 上界、
 * 第 4 道敏感列脱敏黑名单（闸门编号即 {@code Decision#getGate()} 的返回值）。
 * 第 2 道「只读账号」在执行层（数据库连接本身只读），由集成测试覆盖。
 *
 * <p>不起 Spring 上下文、不连数据库，随默认单测套件即可运行。
 *
 * <p>本类里最要紧的一条是 {@link #sensitiveColumnIsBlockedEvenIfWhitelisted()}：它喂一份
 * 被人为塞进敏感列的白名单。没有这条用例，黑名单的断言就是恒真的——
 * 生产白名单里根本没有敏感列，第 4 道永远不会被触发，也就证明不了它独立于白名单生效。
 */
class AiQueryGateTest {

    // ------------------------------------------------------------------ 白名单闸门

    @Test
    void passesBothWhitelistedViews() {
        assertTrue(AiQueryGate.check(query("v_ai_product_overview",
                List.of("product_id", "product_name", "price"), null, null, 10)).passed());
        assertTrue(AiQueryGate.check(query("v_ai_comment_aspect",
                List.of("product_id", "aspect", "sample_count"), null, null, 10)).passed());
    }

    @Test
    void rejectsViewOutsideWhitelist() {
        AiQueryGate.Decision d = AiQueryGate.check(query("pms_member", List.of("id"), null, null, 10));
        assertEquals(1, d.getGate(), "不在白名单的视图必须走第①道");
    }

    @Test
    void rejectsColumnOutsideView() {
        // price 是 product_overview 的列，不是 comment_aspect 的
        AiQueryGate.Decision d = AiQueryGate.check(query("v_ai_comment_aspect", List.of("price"), null, null, 10));
        assertEquals(1, d.getGate());
    }

    @Test
    void rejectsEmptyColumns() {
        assertEquals(1, AiQueryGate.check(query("v_ai_product_overview", List.of(), null, null, 10)).getGate());
        assertEquals(1, AiQueryGate.check(query("v_ai_product_overview", null, null, null, 10)).getGate());
    }

    @Test
    void rejectsNullParam() {
        assertEquals(1, AiQueryGate.check(null).getGate());
    }

    // ------------------------------------------------------------------ 脱敏黑名单闸门

    @Test
    void sensitiveColumnIsBlockedEvenIfWhitelisted() {
        // 人为把 member_phone 塞进白名单 —— 模拟"将来谁扩视图时把敏感列带进来了"
        Map<String, Set<String>> doctored = new LinkedHashMap<>();
        doctored.put("v_ai_product_overview", Set.of("product_id", "member_phone"));

        AiQueryGate.Decision d = AiQueryGate.check(
                query("v_ai_product_overview", List.of("member_phone"), null, null, 10), doctored);
        assertEquals(4, d.getGate(), "第④道必须独立于白名单生效（否则它是恒真断言）");
    }

    @Test
    void sensitiveColumnIsCheckedInFiltersAndOrderByToo() {
        AiQueryGate.Decision viaFilter = AiQueryGate.check(query("v_ai_product_overview",
                List.of("product_id"), List.of(filter("member_ip", "eq", "1.2.3.4")), null, 10));
        assertEquals(4, viaFilter.getGate());

        AiQueryGate.Decision viaOrder = AiQueryGate.check(query("v_ai_product_overview",
                List.of("product_id"), null, List.of(order("product_content", "asc")), 10));
        assertEquals(4, viaOrder.getGate());
    }

    @Test
    void productionWhitelistHasZeroSensitiveHits() {
        // 逐列复核生产白名单：两片视图暴露的 14 列，一列都不许命中黑名单
        int hits = 0;
        for (Set<String> cols : AiQueryGate.views().values()) {
            for (String col : cols) {
                if (!AiQueryGate.check(query(viewOf(col), List.of(col), null, null, 10)).passed()) {
                    // 这里只关心黑名单这一类；列本身一定属于它自己的视图，所以不为通过的就是黑名单命中
                    hits++;
                }
            }
        }
        assertEquals(0, hits, "生产白名单不该有任何列命中脱敏黑名单");
        assertEquals(14, AiQueryGate.views().values().stream().mapToInt(Set::size).sum());
    }

    // ------------------------------------------------------------------ LIMIT 闸门

    @Test
    void rejectsLimitOverMaxInsteadOfTruncating() {
        AiQueryGate.Decision d = AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"), null, null, 201));
        assertEquals(3, d.getGate(), "超上界要**拒**，不是截断成 200");
        assertThat(d.getReason()).contains("200");
    }

    @Test
    void acceptsLimitExactlyAtMax() {
        assertTrue(AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"), null, null,
                AiQueryGate.MAX_LIMIT)).passed());
    }

    @Test
    void rejectsLimitMissingOrBelowOne() {
        assertEquals(3, AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"), null, null, null)).getGate());
        assertEquals(3, AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"), null, null, 0)).getGate());
        assertEquals(3, AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"), null, null, -5)).getGate());
    }

    // ------------------------------------------------------------------ op / dir 枚举

    @Test
    void rejectsOpOutsideEnum() {
        assertEquals(1, AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"),
                List.of(filter("product_id", "drop", 1)), null, 10)).getGate());
        assertTrue(AiQueryGate.OPS.contains("in"));
        assertFalse(AiQueryGate.OPS.contains("or"));
    }

    @Test
    void inRequiresNonEmptyArray() {
        assertEquals(1, AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"),
                List.of(filter("product_id", "in", "1,2,3")), null, 10)).getGate());
        assertTrue(AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"),
                List.of(filter("product_id", "in", List.of(1, 2, 3))), null, 10)).passed());
    }

    @Test
    void rejectsDirOutsideAscDesc() {
        assertEquals(1, AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"),
                null, List.of(order("product_id", "DESC; DROP TABLE x")), 10)).getGate());
        assertTrue(AiQueryGate.check(query("v_ai_product_overview", List.of("product_id"),
                null, List.of(order("product_id", "DESC")), 10)).passed());
    }

    // ------------------------------------------------------------------ SQL 形状（值全绑定）

    @Test
    void buildSqlBindsValuesAndExpandsIn() {
        AiQueryParam p = query("v_ai_product_overview",
                List.of("product_id", "product_name"),
                List.of(filter("product_name", "like", "%耳机%"), filter("stock", "gt", 0)),
                List.of(order("product_id", "desc")), 20);
        String sql = ReadOnlyQueryExecutor.buildSql(p);
        assertEquals("SELECT product_id, product_name FROM v_ai_product_overview"
                + " WHERE product_name LIKE ? AND stock > ? ORDER BY product_id DESC LIMIT 20", sql);
        assertThat(sql).doesNotContain("%耳机%");

        String inSql = ReadOnlyQueryExecutor.buildSql(query("v_ai_comment_aspect",
                List.of("aspect"), List.of(filter("aspect", "in", List.of("a", "b", "c"))), null, 5));
        assertEquals("SELECT aspect FROM v_ai_comment_aspect WHERE aspect IN (?,?,?) LIMIT 5", inSql);
    }

    // ------------------------------------------------------------------ helpers

    private static String viewOf(String col) {
        for (Map.Entry<String, Set<String>> e : AiQueryGate.views().entrySet()) {
            if (e.getValue().contains(col)) {
                return e.getKey();
            }
        }
        throw new IllegalArgumentException("no view owns column " + col);
    }

    private static AiQueryParam query(String view, List<String> columns,
                                      List<AiQueryParam.Filter> filters,
                                      List<AiQueryParam.OrderBy> orderBy, Integer limit) {
        AiQueryParam p = new AiQueryParam();
        p.setView(view);
        p.setColumns(columns);
        p.setFilters(filters);
        p.setOrderBy(orderBy);
        p.setLimit(limit);
        return p;
    }

    private static AiQueryParam.Filter filter(String col, String op, Object value) {
        AiQueryParam.Filter f = new AiQueryParam.Filter();
        f.setCol(col);
        f.setOp(op);
        f.setValue(value);
        return f;
    }

    private static AiQueryParam.OrderBy order(String col, String dir) {
        AiQueryParam.OrderBy o = new AiQueryParam.OrderBy();
        o.setCol(col);
        o.setDir(dir);
        return o;
    }
}
