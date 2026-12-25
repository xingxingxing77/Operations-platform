package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 运营修复计划列表接口的"投影 ↔ 实现"字段对齐测试：校验数据库类
 * {@code OpsRepairPlanRepository} 的列表查询取出的列与 API 投影
 * （{@code docs/api/ops-api.yaml} 的 {@code PlanSummary}）声明的字段一一对应。
 * 不启动容器，直接扫描数据库类源码与 YAML。
 *
 * <p>背景：数据库表 {@code ops_repair_plan} 有 {@code created_by} 列（见 {@code document/sql/upgrade-ops-tables.sql}），
 * 投影也声明了 {@code created_by} / {@code created_at}，但列表 SELECT 实际取的是
 * {@code approved_by} / {@code create_time}，导致前端只能把发起人显示成"后端未回传"。
 * 为此固定三条规则：投影声明了的字段列表查询必须回传；确实不回传的字段必须登记进 {@code NOT_SHIPPED}
 * 并写明理由；已实现回传的条目要及时注销，防止白名单变成无人清理的垃圾堆。
 *
 * <p>边界：本测试只证明"列名出现在列表 SELECT 里"，不证明"值真的回了"——后者需要起专属容器走
 * HTTP（形态见 {@code OpsApprovalChainIT}）。
 * 断言有效性验证：从列表 SELECT 中删掉 {@code p.created_by}，第一条用例应当恰好失败。
 */
class OpsRepairPlanListFieldParityTest {

    /** 列表查询的定位锚点：数据库类里有多条查询，只有列表这条带这个 FROM 子句，因此用它而不是整段 SELECT 定位。 */
    private static final String LIST_FROM = "FROM ops_repair_plan p";

    /**
     * 投影声明了、但列表接口有意不回传的字段白名单：键为字段名，值为不回传的理由。
     *
     * <p>字段一旦真正实现回传，必须同步从这里移除对应条目，否则 notShippedLedgerHasNoStaleEntry 会失败。
     */
    private static final Map<String, String> NOT_SHIPPED = new LinkedHashMap<>();

    static {
        // 表列真名是 create_time，前端归一层已把它映射成投影名 created_at（见 src/apis/ops.ts 与
        // repairs/index.vue）；为对齐 API 命名去改表列名会破坏前端，因此不改真源列名，
        // 把 created_at 登记为有意不回传。
        NOT_SHIPPED.put("created_at", "表列真名是 create_time，前端归一层已映射（MO-F4n 真机证）；⛔ 为对齐契约去改表列名");
    }

    @Test
    void listQueryShipsEveryProjectedField() throws Exception {
        List<String> columns = listColumns();
        List<String> projected = planSummaryFields();

        assertThat(projected)
                .as("投影 PlanSummary 至少要有 id/created_by 这几枚（⛔ 空列表 ⇒ 本闸空转）")
                .contains("id", "created_by");

        Set<String> missing = new LinkedHashSet<>();
        for (String field : projected) {
            if (columns.contains(field) || NOT_SHIPPED.containsKey(field)) {
                continue;
            }
            missing.add(field);
        }
        assertThat(missing)
                .as("投影声明了但列表 SELECT 没取的字段（要么补进 SELECT，要么登记到 NOT_SHIPPED 并写明理由）"
                        + "；当前 SELECT 列 = " + columns)
                .isEmpty();
    }

    @Test
    void createdByIsActuallySelected() throws Exception {
        assertThat(listColumns())
                .as("真源表有 created_by 列（upgrade-ops-tables.sql:120）、投影也声明了它"
                        + " ⇒ 列表 SELECT 必须取 `p.created_by`，否则前端只能念\"发起人后端未回传\"")
                .contains("created_by");
    }

    @Test
    void detailShipsApprovalRequired() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        String src = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanService.java"),
                StandardCharsets.UTF_8);
        int head = src.indexOf("public CommonResult<Map<String, Object>> repairPlanDetail(");
        assertThat(head).as("找不到详情口 repairPlanDetail（锚点过期，先量清楚新形状）").isGreaterThanOrEqualTo(0);
        int next = src.indexOf("@RequestMapping", head);
        String body = stripLineComments(src.substring(head, next < 0 ? src.length() : next));

        // 详情接口必须把"该动作是否需要审批"一并回传给页面：免审批动作会停在 PRECHECKED(2) 状态，
        // 页面若缺少这个字段就只能识别 APPROVED(4)，免审批的流转在后台界面上将永远无法触发。
        assertThat(body)
                .as("详情口没回 approval_required ⇒ 前端只能按需审批处理（fail-closed），L1 动作在页面上不可执行")
                .contains("data.put(\"approval_required\"")
                .contains("actionRegistry.approvalRequired(");
    }

    /**
     * 去掉源码里的 {@code //} 行注释与块注释后再做匹配。
     * 直接扫原文时，把 {@code data.put("approval_required", …)} 注释掉后仍会命中注释里的同一串文本，
     * 断言形同虚设；先剥注释，被注释掉的代码才算真正离开匹配范围。
     */
    private static String stripLineComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inBlock = false;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (inBlock) {
                int close = trimmed.indexOf("*/");
                if (close < 0) {
                    out.append('\n');
                    continue;
                }
                inBlock = false;
            }
            if (trimmed.startsWith("//")) {
                out.append('\n');
                continue;
            }
            if (trimmed.startsWith("/*")) {
                if (!trimmed.contains("*/")) {
                    inBlock = true;
                }
                out.append('\n');
                continue;
            }
            int idx = line.indexOf("//");
            out.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        return out.toString();
    }

    @Test
    void notShippedLedgerHasNoStaleEntry() throws Exception {
        List<String> columns = listColumns();
        List<String> stale = new ArrayList<>();
        for (String field : NOT_SHIPPED.keySet()) {
            if (columns.contains(field)) {
                stale.add(field);
            }
        }
        assertThat(stale)
                .as("这些字段已经回了，却还挂在 NOT_SHIPPED 里 ⇒ 白名单变成垃圾桶（本族缺陷就是这么长出来的）："
                        + "去 OpsRepairPlanListFieldParityTest.NOT_SHIPPED 注销它们")
                .isEmpty();
        for (Map.Entry<String, String> e : NOT_SHIPPED.entrySet()) {
            assertThat(e.getValue())
                    .as("NOT_SHIPPED 的每一项都要写明\"为什么可以没有\"，否则下一个人只会照抄")
                    .isNotBlank();
        }
    }

    // ------------------------------------------------------------------
    // 取数
    // ------------------------------------------------------------------

    /** 从数据库类源码中提取列表 SELECT 的列清单：展开 Java 字符串拼接，去掉表别名前缀。 */
    private static List<String> listColumns() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        String src = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanRepository.java"),
                StandardCharsets.UTF_8);

        // 只靠 FROM 子句定位会先撞上同一接口里位置更靠前的分页 COUNT 查询；
        // 两者靠 JDBC 调用方式区分：列表取行走 jdbcQuery（返回多行），计数走 jdbcScalar（返回单个数）。
        int from = -1;
        int select = -1;
        int cursor = 0;
        while (true) {
            int f = src.indexOf(LIST_FROM, cursor);
            if (f < 0) {
                break;
            }
            int s = src.lastIndexOf("\"SELECT", f);
            if (s >= 0 && "jdbcQuery".equals(callerBefore(src, s))) {
                from = f;
                select = s;
                break;
            }
            cursor = f + 1;
        }
        if (from < 0 || select < 0) {
            fail("在 OpsRepairPlanRepository 里找不到**列表那条**查询（锚点 \"" + LIST_FROM
                    + "\" + 调用者 jdbcQuery(）⇒ 要么列表改了表/别名/取数方式，要么本闸的锚点过期（⛔ 直接删闸，"
                    + "先量清楚新形状）");
        }
        String chunk = src.substring(select, from);
        // 把 Java 字符串拼接展开成一条平铺的 SQL 片段
        String flat = chunk.replace("\"", " ").replace("+", " ").replaceAll("\\s+", " ").trim();
        if (!flat.startsWith("SELECT")) {
            fail("取到的片段不是以 SELECT 开头：" + flat);
        }
        List<String> out = new ArrayList<>();
        Pattern aliasPattern = Pattern.compile("(?i).*\\bAS\\s+([a-z0-9_]+)\\s*$");
        for (String raw : flat.substring("SELECT".length()).split(",")) {
            String col = raw.trim();
            if (col.isEmpty()) {
                continue;
            }
            Matcher alias = aliasPattern.matcher(col);
            if (alias.matches()) {
                out.add(alias.group(1));
                continue;
            }
            int dot = col.lastIndexOf('.');
            out.add(dot >= 0 ? col.substring(dot + 1) : col);
        }
        return out;
    }

    /** 判断某个位置之前的 SELECT 字面量属于哪次 JDBC 调用（向前找最近的一个调用名）。 */
    private static String callerBefore(String src, int pos) {
        int best = -1;
        String kind = null;
        for (String k : List.of("jdbcQuery(", "jdbcScalar(", "jdbcUpdate(")) {
            int i = src.lastIndexOf(k, pos);
            if (i > best) {
                best = i;
                kind = k.substring(0, k.length() - 1);
            }
        }
        return kind;
    }

    /** 从 ops-api.yaml 中提取 PlanSummary 的属性键集合（按 8 空格缩进层解析）。 */
    private static List<String> planSummaryFields() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        String yaml = Files.readString(root.resolve("docs/api/ops-api.yaml"), StandardCharsets.UTF_8);

        Matcher head = Pattern.compile("(?m)^    PlanSummary:\\s*$").matcher(yaml);
        if (!head.find()) {
            fail("ops-api.yaml 里找不到 `    PlanSummary:` 定义");
        }
        int start = head.end();
        Matcher nextBlock = Pattern.compile("(?m)^    [A-Za-z]").matcher(yaml);
        nextBlock.region(start, yaml.length());
        int end = nextBlock.find() ? nextBlock.start() : yaml.length();
        String block = yaml.substring(start, end);

        List<String> keys = new ArrayList<>();
        Matcher prop = Pattern.compile("(?m)^        ([a-z_]+):").matcher(block);
        while (prop.find()) {
            keys.add(prop.group(1));
        }
        return keys;
    }
}
