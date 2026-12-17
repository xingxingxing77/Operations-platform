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
 * 人工报障口 {@code POST /ops/incidents} 的行为验证（集成测试）。
 *
 * <p>验证的重点是「报上去的内容到底落在哪、由谁写入」，而不是只看返回了 200：
 * <ol>
 *   <li>落库 {@code source=2}（人工），{@code status} 取 DDL 默认值 1（OPEN）。status 列不在任何
 *       运行账号的列级 INSERT 清单里，创建入口插不出「一创建就已解决」的事件；</li>
 *   <li>指纹沿用自动检测器的文法 {@code {rule}:{对象主键}:{对象表名}}（第二段是订单主键 order_id，
 *       不是 order_sn），人工轨的 rule 位固定为 {@code MANUAL}；order_id 由 order_sn 解析出来后一并落列；</li>
 *   <li>归并而不是新建：同一指纹仍处于活动状态集 {1,2,3,5} 时，第二次报障返回<b>同一个</b> incident_no，
 *       表里仍只有一行。数据库唯一键 {@code uk_ops_incident_fp_active} 是最终兜底，应用侧只做读取回落；</li>
 *   <li>已有事件是终态（status=4）时，同指纹可以再建新事件（终态行的生成列置 NULL，唯一键的坑位已让出）；</li>
 *   <li>审计 {@code actor} 只从 Sa-Token 会话取，请求体里伪造的 {@code "actor":"attacker"} 必须被忽略；</li>
 *   <li>{@code description} 不能静默丢弃，要落到证据行（{@code collected_by=human}）；</li>
 *   <li>title 为空 / order_sn 解析不到订单时，返回结构化拒绝与稳定的机器码，且零行入库。</li>
 * </ol>
 *
 * <p>夹具订单号段 991_401~991_403（oms_order.id 与 ops_incident.order_id 使用同一编号）；
 * {@code @BeforeEach} 先断言「本号段之外零行」，{@code @AfterEach} 删净夹具并回读为零。
 * 写库只发生在本测试自起的一次性容器里，不碰真实 {@code mall} 库。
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
@Import(AdminItAuthSeam.class) // /ops/** 受 admin 登录校验保护，需注入测试用登录态（与 OpsDashboardIT 相同的做法）
class OpsIncidentWriteIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long ORDER_A = 991_401L;
    private static final long ORDER_B = 991_402L;
    private static final long ORDER_C = 991_403L;
    private static final String SEG = ORDER_A + "," + ORDER_B + "," + ORDER_C;

    private static final String SN_A = "IT-WO22-991401";
    private static final String SN_B = "IT-WO22-991402";
    private static final String SN_C = "IT-WO22-991403";

    /** 人工轨指纹的取值：rule 位固定为 MANUAL，第二段是订单主键，第三段是表名；与自动检测器生成指纹的文法一致 */
    private static final String FP_A = "MANUAL:" + ORDER_A + ":oms_order";

    /** 事件号文法：{@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}，与检测器生成事件号的 new_incident_no 同形 */
    private static final Pattern INCIDENT_NO = Pattern.compile("^INC-\\d{8}-[0-9A-HJ-KMNPQRSTVWXYZ]{8}$");

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        seedOrder(ORDER_A, SN_A);
        seedOrder(ORDER_B, SN_B);
        seedOrder(ORDER_C, SN_C);
        // 前提先自证：确认除本夹具外没有别的人工轨事件，后面的归并/计数类断言才成立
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

    /** 预置一条已终态（status=4 RESOLVED）的人工轨事件：生成列 fingerprint_active 随之置 NULL，不再占用唯一键的坑位 */
    private static void seedTerminalIncident(String incidentNo, long orderId, String sn) {
        update("INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count, resolved_at, source)"
                + " VALUES ('" + incidentNo + "', 'MANUAL:" + orderId + ":oms_order', 'MANUAL_REPORT', 2, 4, "
                + orderId + ", '" + sn + "', 'IT 终态人工事件', NOW(), NOW(), 1, NOW(), 2)");
    }

    // ---------------- 用例 ----------------

    @Test
    @DisplayName("①报障落库：POST 回 200 + data.incident_no，source=2/status=1/order_id 与指纹文法齐，且 GET 列表读得到那条")
    void manualReportLandsAsOpenIncidentAndIsReadable() throws Exception {
        JsonNode data = report(SN_A, "付款后订单状态没变", "订单 " + SN_A + " 已支付但仍是待付款");
        String incidentNo = data.get("incident_no").asText();
        assertThat(INCIDENT_NO.matcher(incidentNo).find()).as("事件号文法 INC-yyyyMMdd-Crockford8").isTrue();
        assertThat(data.get("created").asBoolean()).as("新建 ⇒ created=true").isTrue();
        assertThat(data.has("resolved_at")).as("报障回读行必须带 resolved_at").isTrue();
        assertThat(data.get("resolved_at").isNull()).as("新建事件未终结 ⇒ resolved_at 为 null").isTrue();
        assertThat(data.has("owner_admin_id")).as("报障回读行必须带 owner_admin_id").isTrue();
        assertThat(data.get("owner_admin_id").isNull()).as("新建事件未指派 ⇒ owner_admin_id 为 null").isTrue();
        assertThat(data.has("owner_username")).as("报障回读行必须带 owner_username").isTrue();
        assertThat(data.get("owner_username").isNull()).isTrue();
        assertThat(data.has("owner_nick_name")).as("报障回读行必须带 owner_nick_name").isTrue();
        assertThat(data.get("owner_nick_name").isNull()).isTrue();
        assertThat(data.get("severity").asInt()).as("旧三键请求 severity 取默认 2").isEqualTo(2);
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE incident_no = '" + incidentNo
                + "' AND domain_override IS NULL")).as("旧三键请求不写 domain_override").isEqualTo(1L);

        assertThat(scalar("SELECT source FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("source=2 人工").isEqualTo(2L);
        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("status 取 DDL 默认 1 OPEN（⛔ 创建口插不出终态）").isEqualTo(1L);
        assertThat(scalar("SELECT order_id FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("order_sn 解析出的主键一并落列").isEqualTo(ORDER_A);
        assertThat(text("SELECT fingerprint FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("指纹 = MANUAL:{订单主键}:oms_order（第二段是主键，⛔ 不是 order_sn）").isEqualTo(FP_A);

        // 正向对照：写入口真落库后，读接口必须能读到这条（不能只凭返回 200 就认为写入成功）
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

        // domain 由指纹的规则前缀派生（MANUAL 前缀对应订单域 A）；列表的筛选参数与返回的 domain 字段取值一致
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
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE incident_no = 'INC-ITWO5-B3'"
                + " AND domain_override IS NULL")).as("既有行 domain_override 为 NULL 仍按指纹派生").isEqualTo(1L);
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
        // mall-admin 使用的数据库账号 ops_writer_admin 只有 UPDATE(status, resolved_at) 两列的写权限：
        // 归并分支只能做「读取回落」，没有权限顺手补计 detect_count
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

    @Test
    @DisplayName("⑨写证据失败 ⇒ 500/WRITE_FAILED，事件 0 行、证据/审计 0 行（半截提交回归）")
    void evidenceFailureLeavesNoIncidentRow() throws Exception {
        ItSql.executeAsRoot("DROP TRIGGER IF EXISTS chk_it_evidence",
                "CREATE TRIGGER chk_it_evidence BEFORE INSERT ON ops_incident_evidence"
                        + " FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'chk_it_evidence'");
        try {
            mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"order_sn\":\"" + SN_A + "\",\"title\":\"证据写不进去的事件\","
                                    + "\"description\":\"这一条证据应当写失败\"}"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(500))
                    .andExpect(jsonPath("$.message").value("WRITE_FAILED"));
            assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id = " + ORDER_A))
                    .as("写证据失败 ⇒ 事件行必须回滚").isZero();
            assertThat(scalar("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id IN"
                    + " (SELECT id FROM ops_incident WHERE order_id = " + ORDER_A + ")")).isZero();
            assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id IN"
                    + " (SELECT id FROM ops_incident WHERE order_id = " + ORDER_A + ")")).isZero();
        } finally {
            ItSql.executeAsRoot("DROP TRIGGER IF EXISTS chk_it_evidence");
        }
    }

    @Test
    @DisplayName("⑩报障回读失败 ⇒ 500/WRITE_FAILED 且事件/证据/审计 0 行（回读在提交前）；触发器移除后阳性对照成功落库")
    void reportReadbackFailureLeavesNoRows() throws Exception {
        ItSql.executeAsRoot("DROP TRIGGER IF EXISTS chk_it_incident_no_shift",
                "CREATE TRIGGER chk_it_incident_no_shift BEFORE INSERT ON ops_incident"
                        + " FOR EACH ROW SET NEW.incident_no = CONCAT(NEW.incident_no, '-X')");
        try {
            mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"order_sn\":\"" + SN_A + "\",\"title\":\"回读失败的事件\","
                                    + "\"description\":\"这一条回读应当失败\"}"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(500))
                    .andExpect(jsonPath("$.message").value("WRITE_FAILED"));
            assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id = " + ORDER_A))
                    .as("回读失败 ⇒ 事件行必须回滚，不能出现「报失败但已提交」").isZero();
            assertThat(scalar("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id IN"
                    + " (SELECT id FROM ops_incident WHERE order_id = " + ORDER_A + ")")).isZero();
            assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id IN"
                    + " (SELECT id FROM ops_incident WHERE order_id = " + ORDER_A + ")")).isZero();
        } finally {
            ItSql.executeAsRoot("DROP TRIGGER IF EXISTS chk_it_incident_no_shift");
        }

        // 阳性对照：触发器移除后同一请求成功并落库
        JsonNode data = report(SN_A, "回读恢复后的事件", "阳性对照");
        assertThat(data.get("created").asBoolean()).isTrue();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id = " + ORDER_A)).isEqualTo(1L);
    }

    @Test
    @DisplayName("⑪可选 domain/severity：{domain:'C',severity:1} 落库且在回读/列表/详情一致，审计 detail 追加两键")
    void reportAcceptsOptionalDomainAndSeverity() throws Exception {
        JsonNode data = reportWithExtras(SN_A, "业务域覆盖靶", "带业务域与严重度",
                "\"domain\":\"C\",\"severity\":1");
        String incidentNo = data.get("incident_no").asText();
        assertThat(data.get("created").asBoolean()).isTrue();
        assertThat(data.get("severity").asInt()).as("显式 severity=1").isEqualTo(1);
        assertThat(data.get("domain").asText()).as("显式覆盖 domain=C").isEqualTo("C");
        assertThat(scalar("SELECT severity FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .isEqualTo(1L);
        assertThat(text("SELECT domain_override FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("domain_override 落库").isEqualTo("C");

        String detail = text("SELECT detail FROM ops_audit_event WHERE action = 'CREATE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')");
        JsonNode detailJson = JSON.readTree(detail);
        assertThat(detailJson.get("incident_no").asText()).isEqualTo(incidentNo);
        assertThat(detailJson.get("order_sn").asText()).isEqualTo(SN_A);
        assertThat(detailJson.get("domain").asText()).as("审计 detail 追加 domain").isEqualTo("C");
        assertThat(detailJson.get("severity").asInt()).as("审计 detail 追加 severity").isEqualTo(1);

        mockMvc.perform(get("/ops/incidents").param("domain", "C").param("keyword", SN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.list[0].domain").value("C"))
                .andExpect(jsonPath("$.data.list[0].severity").value(1));
        mockMvc.perform(get("/ops/incidents").param("domain", "A").param("keyword", SN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
        mockMvc.perform(get("/ops/incidents/" + incidentNo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incident.domain").value("C"))
                .andExpect(jsonPath("$.data.incident.severity").value(1));
    }

    @Test
    @DisplayName("⑫非法 domain/severity：固定错码且零写入；不存在的 order_sn + 非法 domain 先报 DOMAIN_INVALID")
    void invalidDomainAndSeverityAreRejectedWithoutWrites() throws Exception {
        String priorityBody = "{\"order_sn\":\"IT-WO22-NO-SUCH-ORDER\",\"title\":\"优先级试枪\","
                + "\"domain\":\"Z\"}";
        mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON).content(priorityBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("INCIDENT_DOMAIN_INVALID")));
        String prioritySeverity = "{\"order_sn\":\"IT-WO22-NO-SUCH-ORDER\",\"title\":\"优先级试枪\","
                + "\"severity\":5}";
        mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON).content(prioritySeverity))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("INCIDENT_SEVERITY_INVALID")));

        String[][] cases = {
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"domain\":\"Z\"}", "INCIDENT_DOMAIN_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"domain\":\"a\"}", "INCIDENT_DOMAIN_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"domain\":1}", "INCIDENT_DOMAIN_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"severity\":0}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"severity\":5}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"severity\":\"high\"}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"severity\":1.5}", "INCIDENT_SEVERITY_INVALID"},
                {"{\"order_sn\":\"" + SN_A + "\",\"title\":\"非法参数靶\",\"severity\":true}", "INCIDENT_SEVERITY_INVALID"},
        };
        for (String[] c : cases) {
            mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON).content(c[0]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(c[1])));
        }
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("全部非法参数拒绝路径不得留下半行").isZero();
    }

    @Test
    @DisplayName("⑬同指纹活动态归并：新请求不同 domain/severity 不覆盖既有行，created=false 回既有值，不新增证据/审计")
    void mergeDoesNotOverwriteExistingDomainOrSeverity() throws Exception {
        JsonNode first = reportWithExtras(SN_A, "归并域分级靶", "第一枪", "\"domain\":\"C\",\"severity\":1");
        String incidentNo = first.get("incident_no").asText();
        JsonNode second = reportWithExtras(SN_A, "归并域分级靶（不同域与级）", "第二枪",
                "\"domain\":\"D\",\"severity\":4");

        assertThat(second.get("created").asBoolean()).as("活动态归并 ⇒ created=false").isFalse();
        assertThat(second.get("incident_no").asText()).isEqualTo(incidentNo);
        assertThat(second.get("severity").asInt()).as("既有 severity 不被覆盖").isEqualTo(1);
        assertThat(second.get("domain").asText()).as("既有有效 domain 不被覆盖").isEqualTo("C");
        assertThat(scalar("SELECT severity FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .isEqualTo(1L);
        assertThat(text("SELECT domain_override FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .isEqualTo("C");
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE fingerprint = 'MANUAL:" + ORDER_A + ":oms_order'"))
                .as("同指纹只占一个活动坑").isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("归并不新增证据").isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("归并不新增审计").isEqualTo(1L);
    }

    // ---------------- 辅助方法 ----------------

    private JsonNode report(String orderSn, String title, String description) throws Exception {
        return JSON.readTree(reportRaw("{\"order_sn\":\"" + orderSn + "\",\"title\":\"" + title
                + "\",\"description\":\"" + description + "\"}")).get("data");
    }

    private JsonNode reportWithExtras(String orderSn, String title, String description, String extras) throws Exception {
        String json = "{\"order_sn\":\"" + orderSn + "\",\"title\":\"" + title
                + "\",\"description\":\"" + description + "\","
                + extras + "}";
        return JSON.readTree(reportRaw(json)).get("data");
    }

    /** 发起报障并断言基本契约：HTTP 200、业务码 200、data 里带 incident_no；本类所有用例都以它为前置，先钉住状态码与响应信封形状 */
    private String reportRaw(String json) throws Exception {
        return mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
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
