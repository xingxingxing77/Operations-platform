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
 * MO-WRAP-R6④②：计划列表的**投影 ↔ 实现字段对齐闸**（无容器，跑在默认门禁 {@code mvn -o test} 里）。
 *
 * <p>背景（一手读数，2026-10-20）：
 * <ul>
 *   <li>真源表 `ops_repair_plan` **有** {@code created_by VARCHAR(32) NOT NULL DEFAULT 'agent'}
 *       （{@code document/sql/upgrade-ops-tables.sql:120}）；</li>
 *   <li>投影 {@code docs/api/ops-api.yaml} 的 {@code PlanSummary} **声明了** {@code created_by} / {@code created_at}；</li>
 *   <li>但 {@code OpsRepairPlanController} 的列表 SELECT **一枚都没取**（取的是 {@code approved_by} / {@code create_time}）
 *       ⇒ 前端 {@code src/apis/ops.ts:520-524} 只能把发起人念成"后端未回传"。</li>
 * </ul>
 *
 * <p>所以钉三格：<b>投影声明了就得回传</b>、<b>还没回传的必须登记在案</b>、<b>登记过的实现了就得注销</b>。
 * 第三格是自净机制 —— 白名单不许变成垃圾桶（这正是本族缺陷的成因：没有"过期即红"的判据）。
 *
 * <p>🔴 <b>本闸只证"列清单里有这枚"，⛔ 不证"值真回了"</b>：要证后者得起专属容器 + Spring/MockMvc
 * （形制见 {@code OpsApprovalChainIT}，⛔ 共享夹具库跑不动 {@code upgrade-ops-user.sql}）。
 * 这半格的口径如实标在这里，⛔ 拿本闸冒充 live HTTP 读数。
 *
 * <p>变异靶：从列表 SELECT 里删掉 {@code p.created_by} ⇒ 第 1 格恰红。
 */
class OpsRepairPlanListFieldParityTest {

    /** 列表 SELECT 的锚点（⛔ 改成整串 `SELECT` 匹配：本控制器有十来条查询，只有这条带这个 FROM）。 */
    private static final String LIST_FROM = "FROM ops_repair_plan p";

    /**
     * 投影里声明了、但列表行**故意不回**的字段 ⇒ 键 = 字段名，值 = 为什么可以没有。
     *
     * <p>🔴 第 3 格会把"已经回了却还留在这里"的项判红 —— 所以修完必须来这儿注销。
     */
    private static final Map<String, String> NOT_SHIPPED = new LinkedHashMap<>();

    static {
        // 表列名就叫 `create_time`（与 ops 全族一致的右上角时间列名，见 upgrade-ops-tables.sql:105），
        // 投影那枚 `created_at` 是 B-6 那版契约的命名；前端归一层已把 `create_time` 退到 `created_at`
        // （src/apis/ops.ts:520-524 的 MO-F4n 真机证 + repairs/index.vue:154-157）⇒ 不改真源名、不破坏前端。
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
                "mall-admin/src/main/java/com/dev/mall/controller/OpsRepairPlanController.java"),
                StandardCharsets.UTF_8);
        int head = src.indexOf("public CommonResult<Map<String, Object>> repairPlanDetail(");
        assertThat(head).as("找不到详情口 repairPlanDetail（锚点过期，先量清楚新形状）").isGreaterThanOrEqualTo(0);
        int next = src.indexOf("@RequestMapping", head);
        String body = stripLineComments(src.substring(head, next < 0 ? src.length() : next));

        // 🔴 R1（F-02）：详情口必须把「该动作要不要审批」投影给页面 —— 免审批 L1 动作停在 PRECHECKED(2)，
        //    页面少了这一格就只认 APPROVED(4)，那条 2→5 的免审批边在后台界面永远点不到。
        assertThat(body)
                .as("详情口没回 approval_required ⇒ 前端只能按需审批处理（fail-closed），L1 动作在页面上不可执行")
                .contains("data.put(\"approval_required\"")
                .contains("actionRegistry.approvalRequired(");
    }

    /**
     * 去掉 `//` 行注释与 `/* … *&#47;` 块注释 —— 🔴 变异实锤：本闸首版直接扫原文，
     * 把 {@code data.put("approval_required", …)} 注释掉后**仍然全绿**（命中的是注释里的同一串）
     * ⇒ 判据恒真。注释掉代码必须真的掉出射程。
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

    /** 从控制器源码里把**列表那条** SELECT 的列清单取出来（去掉表别名前缀、去掉 `where` 变量拼接）。 */
    private static List<String> listColumns() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        String src = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/controller/OpsRepairPlanController.java"),
                StandardCharsets.UTF_8);

        // 🔴 锚点不能只要 `FROM ops_repair_plan p`：同一条列表接口里**分页 COUNT 那条**也带它，
        //    而且位置更靠前（首版就是这么抓到 `SELECT COUNT(*)` 的 ⇒ 红得不对）。
        //    区分靠调用者：列表走 `jdbcQuery(`（要行），count 走 `jdbcScalar(`（要一个数）。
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
            fail("在 OpsRepairPlanController 里找不到**列表那条**查询（锚点 \"" + LIST_FROM
                    + "\" + 调用者 jdbcQuery(）⇒ 要么列表改了表/别名/取数方式，要么本闸的锚点过期（⛔ 直接删闸，"
                    + "先量清楚新形状）");
        }
        String chunk = src.substring(select, from);
        // Java 字符串拼接 → 一条平铺的 SQL 片段
        String flat = chunk.replace("\"", " ").replace("+", " ").replaceAll("\\s+", " ").trim();
        if (!flat.startsWith("SELECT")) {
            fail("取到的片段不是以 SELECT 开头：" + flat);
        }
        List<String> out = new ArrayList<>();
        for (String raw : flat.substring("SELECT".length()).split(",")) {
            String col = raw.trim();
            if (col.isEmpty()) {
                continue;
            }
            int dot = col.lastIndexOf('.');
            out.add(dot >= 0 ? col.substring(dot + 1) : col);
        }
        return out;
    }

    /** 该 SELECT 字面量属于哪次 JDBC 调用（往前找最近的一个）。 */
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

    /** 投影 `PlanSummary.properties` 的键集合（8 空格缩进那一层）。 */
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
