package com.dev.mall.dto;

import java.util.List;

/**
 * A6.1 Text-to-SQL 的 <b>结构化查询对象</b>（闸门输入）。
 *
 * <p>🔴 这里刻意<b>不是 SQL 文本</b>：LLM 只许产出这个对象，字符串拼接发生在 Java 侧、
 * 且列名/视图名/运算符全部先过 {@code AiQueryGate} 的白名单，值一律走 {@code PreparedStatement} 绑定
 * ⇒ 「模型往 SQL 里塞东西」这条路根本不存在（不是"过滤掉坏字符"，是没有那个入口）。
 *
 * <p>形状与 {@code plan/08} 卡·批76 一致：{@code {view, columns[], filters[{col,op,value}], orderBy[{col,dir}], limit}}。
 * {@code op=in} 时 {@code value} 必须是数组，其余运算符必须是标量。
 */
public class AiQueryParam {

    private String view;
    private List<String> columns;
    private List<Filter> filters;
    private List<OrderBy> orderBy;
    private Integer limit;

    public String getView() {
        return view;
    }

    public void setView(String view) {
        this.view = view;
    }

    public List<String> getColumns() {
        return columns;
    }

    public void setColumns(List<String> columns) {
        this.columns = columns;
    }

    public List<Filter> getFilters() {
        return filters;
    }

    public void setFilters(List<Filter> filters) {
        this.filters = filters;
    }

    public List<OrderBy> getOrderBy() {
        return orderBy;
    }

    public void setOrderBy(List<OrderBy> orderBy) {
        this.orderBy = orderBy;
    }

    public Integer getLimit() {
        return limit;
    }

    public void setLimit(Integer limit) {
        this.limit = limit;
    }

    /** 一个过滤条件；{@code op} 只许取 {@code AiQueryGate.OPS} 里的值。 */
    public static class Filter {

        private String col;
        private String op;
        private Object value;

        public String getCol() {
            return col;
        }

        public void setCol(String col) {
            this.col = col;
        }

        public String getOp() {
            return op;
        }

        public void setOp(String op) {
            this.op = op;
        }

        public Object getValue() {
            return value;
        }

        public void setValue(Object value) {
            this.value = value;
        }
    }

    /** 一个排序键；{@code dir} 只许 {@code asc}/{@code desc}（大小写不敏感）。 */
    public static class OrderBy {

        private String col;
        private String dir;

        public String getCol() {
            return col;
        }

        public void setCol(String col) {
            this.col = col;
        }

        public String getDir() {
            return dir;
        }

        public void setDir(String dir) {
            this.dir = dir;
        }
    }
}
