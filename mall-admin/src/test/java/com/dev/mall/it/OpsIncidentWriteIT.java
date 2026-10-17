package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-D104-{@code WO-2.2}：人工报障口 {@code POST /ops/incidents}（04 §A2，卡 M13 第一枚写口）的行为判据。
 *
 * <p>🔴 判据钉的是「报上去的东西到底落在哪、由谁占坑」，不是「回了个 200」：
 * <ol>
 *   <li>落库 {@code source=2}（人工）+ {@code status} 取 DDL 默认 1 OPEN（v1.16 十三轮 P1-1：
 *       incident 的 status <b>不在</b>任何运行账号的列级 INSERT 清单里 ⇒ ⛔ 插不出「一创建就 RESOLVED」）；</li>
 *   <li>指纹沿用检测器的文法 {@code {rule}:{对象主键}:{对象表名}}（⛔ 第二段用 order_sn，02 §1.4），
 *       人工轨的 rule 位固定 {@code MANUAL}；{@code order_id} 由 order_sn 解析出来后一并落列；</li>
 *   <li><b>归并不新建</b>：同指纹还在活动集 {1,2,3,5} 里 ⇒ 第二次报障返回<b>同一个</b> incident_no、
 *       表里仍只有一行（数据库的 {@code uk_ops_incident_fp_active} 是唯一兜底，应用侧只读回落）；</li>
 *   <li>那条<b>已经终态</b>（status=4）⇒ 同指纹可以再建新事件（终态时生成列置 NULL，坑已让出）；</li>
 *   <li>审计 {@code actor} 只从 Sa-Token 可信上下文取 ⇒ 请求体里塞 {@code "actor":"attacker"} 必须被忽略；</li>
 *   <li>{@code description} 有落点（证据行，{@code collected_by=human}），⛔ 静默丢掉；</li>
 *   <li>title 空 / order_sn 解析不出 ⇒ 结构化拒绝 + 稳定机器码，且<b>零行入库</b>。</li>
 * </ol>
 *
 * <p>夹具号段 991_401~991_403（oms_order.id 与 ops_incident.order_id 同号）；{@code @BeforeEach} 先断
 * 「本号段之外零行」，{@code @AfterEach} 删净 + 回读为零。写库只发生在这枚一次性容器里，⛔ 不碰现库 {@code mall}。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-wo22-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-wo22-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 在 admin 登录守卫内（同 OpsDashboardIT 的 seam）
class OpsIncidentWriteIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long ORDER_A = 991_401L;
    private static final long ORDER_B = 991_402L;
    private static final long ORDER_C = 991_403L;
    private static final String SEG = ORDER_A + "," + ORDER_B + "," + ORDER_C;

    private static final String SN_A = "IT-WO22-991401";
    private static final String SN_B = "IT-WO22-991402";
    private static final String SN_C = "IT-WO22-991403";

    /** 检测器文法（{@code mall-ai/app/ops_rules.py:245}）在人工轨上的取值；rule 位 = MANUAL，第二段 = 订单主键 */
    private static final String FP_A = "MANUAL:" + ORDER_A + ":oms_order";

    /** 事件号文法 = {@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}（决策 1.1，与检测器 new_incident_no 同形） */
    private static final Pattern INCIDENT_NO = Pattern.compile("^INC-\\d{8}-[0-9A-HJ-KMNPQRSTVWXYZ]{8}$");

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        seedOrder(ORDER_A, SN_A);
        seedOrder(ORDER_B, SN_B);
        seedOrder(ORDER_C, SN_C);
        // 🔴 前置成立证明：归并/计数类断言只认「除我之外没有别人」
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE fingerprint LIKE 'MANUAL:%'"))
                .as("ops_incident 里本夹具之外不得有人工轨事件").isZero();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM oms_order WHERE id IN (" + SEG + ")"))
                .as("oms_order 残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_audit_event WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))",
                "DELETE FROM ops_incident_evidence WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))",
                "DELETE FROM ops_incident WHERE order_id IN (" + SEG + ")",
                "DELETE FROM oms_order WHERE id IN (" + SEG + ")");
    }

    private static void seedOrder(long id, String sn) {
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                + " receiver_name, receiver_phone)"
                + " VALUES (" + id + ", 991399, '" + sn + "', NOW(), 1, 1, 0, 1,"
                + " 88.00, 88.00, 0, 0, 'IT wo22', '19900099100')");
    }

    /** 预置一条**终态**的人工轨事件（status=4 RESOLVED ⇒ 生成列 fingerprint_active 置 NULL，坑已让出） */
    private static void seedTerminalIncident(String incidentNo, long orderId, String sn) {
        update("INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count, resolved_at, source)"
                + " VALUES ('" + incidentNo + "', 'MANUAL:" + orderId + ":oms_order', 'MANUAL_REPORT', 2, 4, "
                + orderId + ", '" + sn + "', 'IT 终态人工事件', NOW(), NOW(), 1, NOW(), 2)");
    }

    // ---------------- 判据 ----------------

    @Test
    @DisplayName("①报障落库：POST 回 200 + data.incident_no，source=2/status=1/order_id 与指纹文法齐，且 GET 列表读得到那条")
    void manualReportLandsAsOpenIncidentAndIsReadable() throws Exception {
        JsonNode data = report(SN_A, "付款后订单状态没变", "订单 " + SN_A + " 已支付但仍是待付款");
        String incidentNo = data.get("incident_no").asText();
        assertThat(INCIDENT_NO.matcher(incidentNo).find()).as("事件号文法 INC-yyyyMMdd-Crockford8").isTrue();
        assertThat(data.get("created").asBoolean()).as("新建 ⇒ created=true").isTrue();

        assertThat(scalar("SELECT source FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("source=2 人工").isEqualTo(2L);
        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("status 取 DDL 默认 1 OPEN（⛔ 创建口插不出终态）").isEqualTo(1L);
        assertThat(scalar("SELECT order_id FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("order_sn 解析出的主键一并落列").isEqualTo(ORDER_A);
        assertThat(text("SELECT fingerprint FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("指纹 = MANUAL:{订单主键}:oms_order（第二段是主键，⛔ 不是 order_sn）").isEqualTo(FP_A);

        // 阳性对照：写口真落库 ⇒ 读面念得出来（读不到就是没写进去，别拿 200 当交付）
        String body = mockMvc.perform(get("/ops/incidents").param("keyword", SN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        JsonNode list = JSON.readTree(body).get("data").get("list");
        boolean readable = false;
        for (JsonNode row : list) {
            readable |= incidentNo.equals(row.get("incident_no").asText());
        }
        assertThat(readable).as("GET /ops/incidents 必须读得到刚报的那条：" + list).isTrue();

        // WO-5：domain 由指纹的规则前缀派生（MANUAL ⇒ A）；筛选参数与字段同一口径
        JsonNode row = null;
        for (JsonNode r : list) {
            if (incidentNo.equals(r.get("incident_no").asText())) {
                row = r;
            }
        }
        assertThat(row).as("列表里应有刚报那条").isNotNull();
        assertThat(row.get("domain").asText()).as("人工报障 ⇒ 订单域 A").isEqualTo("A");
        mockMvc.perform(get("/ops/incidents").param("domain", "A").param("keyword", SN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1));
        mockMvc.perform(get("/ops/incidents").param("domain", "B").param("keyword", SN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    @DisplayName("①b WO-5：domain 按指纹规则前缀派生（B3:… ⇒ B），筛选 domain=B 命中")
    void domainIsDerivedFromFingerprintRulePrefix() throws Exception {
        update("INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status, order_id, order_sn,"
                + " title, detected_at, last_seen_at, detect_count) VALUES ('INC-ITWO5-B3', 'B3:991403:oms_order',"
                + " 'REFUND_NOT_INITIATED', 2, 2, " + ORDER_C + ", '" + SN_C + "', 'WO-5 域派生靶', NOW(), NOW(), 1)");

        mockMvc.perform(get("/ops/incidents").param("domain", "B"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.list[0].domain").value("B"));
    }

    @Test
    @DisplayName("②description 有落点：证据行 source_type=1、collected_by=human、payload 带报障原文")
    void descriptionIsKeptAsHumanCollectedEvidence() throws Exception {
        String incidentNo = report(SN_B, "库存扣了两次", "描述正文-BRIDGE-991402").get("incident_no").asText();
        String body = mockMvc.perform(get("/ops/incidents/" + incidentNo + "/evidence"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode rows = JSON.readTree(body).get("data");
        assertThat(rows.size()).as("报障应留下一条证据，⛔ 把 description 静默丢掉").isEqualTo(1);
        JsonNode ev = rows.get(0);
        assertThat(ev.get("source_type").asInt()).isEqualTo(1);
        assertThat(ev.get("kind").asText()).as("WO-5：source_type=1 ⇒ kind=db_snapshot")
                .isEqualTo("db_snapshot");
        assertThat(ev.get("collected_by").asText()).as("人工采集的证据标 human，⛔ 冒充 detector")
                .isEqualTo("human");
        assertThat(ev.get("reference_id").asText()).isEqualTo("oms_order:" + ORDER_B);
        assertThat(ev.get("payload").toString()).as("description 原文要能在 payload 里找到")
                .contains("BRIDGE-991402");
    }

    @Test
    @DisplayName("③审计 actor 只从 Sa-Token 会话取：请求体里自报 actor 一律被忽略")
    void auditActorComesFromSessionNotFromBody() throws Exception {
        JsonNode data = JSON.readTree(reportRaw("{\"order_sn\":\"" + SN_A + "\",\"title\":\"自报身份试枪\","
                + "\"description\":\"x\",\"actor\":\"attacker\",\"created_by\":\"attacker\"}"))
                .get("data");
        String incidentNo = data.get("incident_no").asText();
        String actor = text("SELECT a.actor FROM ops_audit_event a JOIN ops_incident i ON i.id = a.incident_id"
                + " WHERE i.incident_no = '" + incidentNo + "' AND a.action = 'CREATE'");
        assertThat(actor).as("actor 必须是会话身份 admin:{loginId}，⛔ 采信请求体")
                .isEqualTo("admin:" + AdminItAuthSeam.IT_ADMIN_ID);
        assertThat(actor).doesNotContain("attacker");
    }

    @Test
    @DisplayName("④同指纹活动态再报 ⇒ 归并回同一事件（表里仍一行），⛔ 不新建第二行、⛔ 不越权改 last_seen_at/detect_count")
    void repeatedReportWhileActiveMergesInsteadOfCreatingSecondRow() throws Exception {
        JsonNode first = report(SN_A, "支付状态不同步", "第一枪");
        JsonNode second = report(SN_A, "支付状态不同步（换了措辞）", "第二枪");

        assertThat(second.get("incident_no").asText())
                .as("归并 ⇒ 返回既有事件号").isEqualTo(first.get("incident_no").asText());
        assertThat(second.get("created").asBoolean()).as("归并分支 created=false").isFalse();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE fingerprint = '" + FP_A + "'"))
                .as("同指纹只占一个活动坑").isEqualTo(1L);
        // mall-admin 的 ops_writer_admin 只有 UPDATE(status,resolved_at) ⇒ 归并是「读回落」，⛔ 顺手补 detect_count
        assertThat(scalar("SELECT detect_count FROM ops_incident WHERE fingerprint = '" + FP_A + "'"))
                .as("detect_count 仍 1（补计数的授权在检测器那侧）").isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id ="
                + " (SELECT id FROM ops_incident WHERE fingerprint = '" + FP_A + "')"))
                .as("归并不再写第二条 CREATE 审计").isEqualTo(1L);
    }

    @Test
    @DisplayName("⑤同指纹已终态 ⇒ 坑已让出，可以再建一条新事件（⛔ 把终态事件当活动坑复用）")
    void sameFingerprintAfterTerminalAllowsANewIncident() throws Exception {
        seedTerminalIncident("INC-ITWO22-TERM01", ORDER_C, SN_C);
        JsonNode data = report(SN_C, "终态之后再报一次", "旧事件已 RESOLVED");
        assertThat(data.get("created").asBoolean()).as("终态 ⇒ 新建").isTrue();
        assertThat(data.get("incident_no").asText()).isNotEqualTo("INC-ITWO22-TERM01");
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE fingerprint = 'MANUAL:" + ORDER_C + ":oms_order'"))
                .as("终态一行 + 新活动一行").isEqualTo(2L);
        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + data.get("incident_no").asText() + "'"))
                .as("新建那条是 OPEN(1)").isEqualTo(1L);
    }

    @Test
    @DisplayName("⑥title 空白 ⇒ 结构化拒绝 + 机器码 INCIDENT_TITLE_REQUIRED，且零行入库")
    void blankTitleIsRejectedWithMachineCodeAndWritesNothing() throws Exception {
        mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_sn\":\"" + SN_A + "\",\"title\":\"   \",\"description\":\"有描述没标题\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("INCIDENT_TITLE_REQUIRED")));
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("拒绝路径不得留下半行").isZero();
    }

    @Test
    @DisplayName("⑦order_sn 解析不到订单 ⇒ 机器码 INCIDENT_ORDER_SN_UNRESOLVED，且零行入库")
    void unknownOrderSnIsRejectedAndWritesNothing() throws Exception {
        mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_sn\":\"IT-WO22-NO-SUCH-ORDER\",\"title\":\"编出来的单号\",\"description\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("INCIDENT_ORDER_SN_UNRESOLVED")));
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("拒绝路径不得留下半行").isZero();
    }

    @Test
    @DisplayName("⑧两笔不同订单各报一次 ⇒ 两行、两个事件号、两个指纹（⛔ 归并门把不同对象吞进同一个坑）")
    void differentOrdersCreateSeparateIncidents() throws Exception {
        JsonNode a = report(SN_A, "订单 A 的问题", "x");
        JsonNode b = report(SN_B, "订单 B 的问题", "y");
        assertThat(a.get("incident_no").asText()).isNotEqualTo(b.get("incident_no").asText());
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + ORDER_A + "," + ORDER_B + ")"))
                .as("两个对象 ⇒ 两条事件").isEqualTo(2L);
        assertThat(scalar("SELECT COUNT(DISTINCT fingerprint) FROM ops_incident WHERE order_id IN ("
                + ORDER_A + "," + ORDER_B + ")")).as("指纹按对象主键分坑").isEqualTo(2L);
    }

    // ---------------- 工装 ----------------

    private JsonNode report(String orderSn, String title, String description) throws Exception {
        return JSON.readTree(reportRaw("{\"order_sn\":\"" + orderSn + "\",\"title\":\"" + title
                + "\",\"description\":\"" + description + "\"}")).get("data");
    }

    /** 门槛判据：真机 POST 回 200/201 且 data 带 incident_no（IT 档先钉住状态码与信封形状） */
    private String reportRaw(String json) throws Exception {
        return mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
    }

    private static void update(String... sqls) {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.executeUpdate(sql);
            }
        } catch (Exception e) {
            throw new IllegalStateException("夹具写失败: " + e.getMessage(), e);
        }
    }

    private static long scalar(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }

    private static String text(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }
}
