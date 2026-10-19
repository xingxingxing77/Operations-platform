package com.dev.mall.it;

import com.dev.mall.ops.ActionRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-M10（契约段/B3 首件）：动作注册表装载与启动校验 + 04 §A6 两读口的判据（卡 M10 步骤 1/3/4）。
 *
 * <p>两块：
 * <ol>
 *   <li><b>接口面</b>（真 HTTP 栈 + 真会话）：`GET /ops/actions` 全量回显 20 条（未启用动作带档位与原因）、
 *       `GET /ops/actions/{name}/schema` 逐字返回参数契约（未启用动作也回显）、未注册动作 ⇒ 404 ACTION_NOT_FOUND；</li>
 *   <li><b>装载校验</b>（`ActionRegistry.fromFile` 直调）：缺格 / 重名 / `impl_ref` 空 / risk_level 越界 /
 *       idempotency_scope 形状非法 / l3_forbidden+enabled=true ⇒ 一律 `IllegalStateException`（fail-loud）；
 *       每把负向刀配"最小合法注册表可装载"的阳性对照。</li>
 * </ol>
 *
 * <p>🔴 变异锚点（批级刀，日志记 sha256）：A=真注册表 `document/ops/actions.yaml` 删一条动作 ⇒ 接口面计数与逐名断言恰红；
 * B=摘"重名"校验 ⇒ 重名格恰红；C=摘 `impl_ref` 空校验 ⇒ impl_ref 格恰红。<b>每刀按字节还原 + sha256 回读</b>。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m10-actions-placeholder-not-a-secret",
        // 🔴 MO-M7b-2b：OpsRepairGateway 的 mall.ops.repair.precheck-secret 是不带默认值的 @Value（fail-loud）
        //    ⇒ 本类开门 mall.ops.enabled=true 就必须显式补它，否则网关 bean 创建时上下文起不来。
        "mall.ops.repair.precheck-secret=it-m7b2b-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 在 admin 登录守卫内 ⇒ 业务判据要带真会话
class ActionRegistryIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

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

    private JsonNode fetch(String path) throws Exception {
        MvcResult r = mockMvc.perform(get(path)).andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static JsonNode find(JsonNode items, String name) {
        for (JsonNode it : items) {
            if (name.equals(it.path("name").asText())) {
                return it;
            }
        }
        return null;
    }

    // ---------- 接口面（§A6 两口） ----------

    @Test
    @DisplayName("目录口径：20 条全量回显 + 逐条不缺格、域/档位取值合法 + registry_fingerprint 下发（行+头一致）")
    void listEchoesAllRegisteredActions() throws Exception {
        MvcResult response = mockMvc.perform(get("/ops/actions"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Ops-Registry-Fingerprint"))
                .andReturn();
        JsonNode body = MAPPER.readTree(response.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.get("code").asInt()).as("CommonResult.code").isEqualTo(200);
        JsonNode items = body.get("data");
        assertThat(items.isArray()).as("data 是数组").isTrue();
        assertThat(items.size()).as("注册表动作条数（document/ops/actions.yaml）").isEqualTo(20);

        // WO-7：内容指纹 —— 每行一枚且全等，响应头与行内一致（registry_version 不随内容涨）
        String fp = items.get(0).path("registry_fingerprint").asText();
        assertThat(fp).as("registry_fingerprint 是 64 位 hex").matches("[0-9a-f]{64}");
        for (JsonNode it : items) {
            assertThat(it.path("registry_fingerprint").asText())
                    .as(it.path("name").asText() + " 的指纹 = 全表同一枚").isEqualTo(fp);
        }
        assertThat(response.getResponse().getHeader("X-Ops-Registry-Fingerprint"))
                .as("响应头与行内指纹一致").isEqualTo(fp);

        List<String> domains = List.of("A", "B", "C", "D", "E");
        List<String> statuses = List.of("candidate", "demo", "needs_guard", "needs_api",
                "readonly", "awaiting_user", "l3_forbidden");
        for (JsonNode it : items) {
            String name = it.path("name").asText();
            assertThat(name).as("action_id 非空").isNotBlank();
            assertThat(domains).as(name + " domain 合法").contains(it.path("domain").asText());
            assertThat(it.path("risk_level").asInt()).as(name + " risk_level∈0..3").isBetween(0, 3);
            assertThat(it.path("enabled").isBoolean()).as(name + " enabled 是布尔").isTrue();
            assertThat(statuses).as(name + " status 合法").contains(it.path("status").asText());
            assertThat(it.path("status_reason").asText()).as(name + " status_reason 非空").isNotBlank();
            assertThat(it.path("idempotency_scope").asText()).as(name + " idempotency_scope 非空").isNotBlank();
            assertThat(it.path("verifier").asText()).as(name + " verifier 非空").isNotBlank();
            assertThat(it.path("impl_ref").asText()).as(name + " impl_ref 非空").isNotBlank();
            // WO-8：展示串⛔ 印内部凭据头名与 /internal/ 路径（安全缺陷）
            for (String field : List.of("status_reason", "verifier", "impl_ref")) {
                String text = it.path(field).asText();
                assertThat(text).as(name + "." + field + " ⛔ 含内部凭据头名")
                        .doesNotContain("X-Mall-Internal-Token");
                assertThat(text).as(name + "." + field + " ⛔ 含 /internal/ 内部口路径")
                        .doesNotContain("/internal/");
            }
        }

        // WO-9：未启用原因码必须可机器判定（通道未验 ⛔ 只写在中文 status_reason 里）
        JsonNode refund = find(items, "execute_approved_refund");
        assertThat(refund).as("注册表必须有 execute_approved_refund").isNotNull();
        assertThat(refund.path("disabled_reason_code").asText())
                .as("通道未验的机器码").isEqualTo("REFUND_CHANNEL_UNVERIFIED");
        JsonNode enabledAction = find(items, "reconcile_order_payment");
        assertThat(enabledAction.path("disabled_reason_code").isNull()
                || enabledAction.path("disabled_reason_code").isMissingNode())
                .as("已启用动作无禁用原因码").isTrue();

        // 阳性对照：抽查一条已知动作的逐字段读数（防"20 条全是壳"）
        // 🔴 MO-M10b：`reconcile_order_payment` 已由 MO-M7f（2026-10-16 07:35，用户令）翻 `enabled=true`
        //    ⇒ 本条从「未启用示范」变成「唯一非只读的启用档动作」（注册表翻任何 enabled 都要连带改本类计数）。
        JsonNode demo = find(items, "reconcile_order_payment");
        assertThat(demo).as("示范动作在目录里").isNotNull();
        assertThat(demo.path("domain").asText()).isEqualTo("A");
        assertThat(demo.path("risk_level").asInt()).isEqualTo(2);
        assertThat(demo.path("enabled").asBoolean()).as("MO-M7f 已翻启用").isTrue();
        assertThat(demo.path("status").asText()).isEqualTo("demo");
        assertThat(demo.path("status_reason").asText()).contains("示范");
        assertThat(demo.path("approval_required").asBoolean()).isTrue();
        assertThat(demo.path("idempotency_scope").asText()).isEqualTo("order:{order_id}:reconcile_payment");
        assertThat(demo.path("verifier").asText()).contains("V1");
        assertThat(demo.path("impl_ref").asText()).contains(":");
    }

    @Test
    @DisplayName("未启用动作全量回显：8 条 enabled=false 各带档位与原因；阳性对照=12 条在启用档（4 只读 + reconcile_order_payment + return_coupon_by_order + reconcile_seckill_stock + replay_es_sync_failure + run_timeout_cancel_sweep + reconcile_stock_lock_ledger + close_paid_order + reconcile_order_stock_delta + reconcile_receive_status）")
    void disabledActionsEchoedWithStatusAndReason() throws Exception {
        JsonNode items = fetch("/ops/actions").get("data");
        List<String> disabledStatuses = new ArrayList<>();
        int enabled = 0;
        for (JsonNode it : items) {
            if (it.path("enabled").asBoolean()) {
                enabled++;
                continue;
            }
            disabledStatuses.add(it.path("status").asText());
            assertThat(it.path("status_reason").asText())
                    .as(it.path("name").asText() + " 未启用必须带原因").isNotBlank();
        }
        assertThat(items.size() - enabled).as("未启用条数（20 条 − 12 条已启用；reconcile_receive_status 于 MO-A4 翻 enabled）")
                .isEqualTo(8);
        // 🔴 D104-1（MO-M11-6b）把 `reconcile_stock_lock_ledger` 从 `awaiting_user` 翻成 `candidate` ⇒
        //    注册表里 `awaiting_user` 这一档**已无住户**（那一行是它唯一的用户）。档位改判的依据是
        //    「该动作过了自己的安全验收」（判定集 L1/E 三发制），⛔ 不许为了保住这条断言把一个已验收的动作
        //    留在 awaiting_user。第四格由 `demo`（execute_approved_refund，资金面未授权）补上。
        // 🔴 MO-M11 复算（2026-10-18）：11-1~11-4 的守卫/写口已落 ⇒ 那四行按现形改 `candidate`（见下方四格）。
        //     本格只钉「仍有三档不可执行档位在回显里」；某行回退由它自己那格承重（四格互不串红）。
        // 🔴 MO-M11-6c（2026-10-19）：reconcile_order_stock_delta 由 needs_api 翻 candidate（写半已落）⇒
        //    `needs_api` 档**已无住户**（那一行是它唯一的用户）⇒ 本格改钉「l3_forbidden + demo 两档在回显里」；
        //    某 action 的档位回退由它自己那格承重（互不串红）。
        assertThat(disabledStatuses).as("两种\"不可执行\"档位都在回显里")
                .contains("l3_forbidden", "demo");
        assertThat(enabled).as("阳性对照：启用档 12 条 = 只读 4 条 + reconcile_order_payment + return_coupon_by_order"
                        + " + reconcile_seckill_stock + replay_es_sync_failure + run_timeout_cancel_sweep"
                        + " + reconcile_stock_lock_ledger + close_paid_order（MO-M12a-3 翻档）"
                        + " + reconcile_order_stock_delta（MO-M11-6c 翻档）"
                        + " + reconcile_receive_status（MO-A4 翻档；⛔ 不是把一切标 false）")
                .isEqualTo(12);
    }

    @Test
    @DisplayName("Q9：reconcile_coupon_quota 档位按现形（写口已建）+ enabled 仍 false + 同行两处过期文案同批裁决")
    void couponQuotaRowMatchesTheBuiltWriteFace() throws Exception {
        JsonNode items = fetch("/ops/actions").get("data");
        JsonNode quota = find(items, "reconcile_coupon_quota");
        assertThat(quota).as("注册表必须有 reconcile_coupon_quota").isNotNull();
        assertThat(quota.path("status").asText())
                .as("D104-3c 写口已建 ⇒ 不再是 needs_api").isEqualTo("candidate");
        assertThat(quota.path("status_reason").asText())
                .as("界面直接上屏 ⇒ 不许再念「没入口」").doesNotContain("无入口");
        assertThat(quota.path("impl_ref").asText())
                .as("impl_ref 不再标 MISSING").doesNotContain("MISSING");
        assertThat(quota.path("enabled").asBoolean())
                .as("缺 HTTP 档 + 审批链端到端 ⇒ ⛔ 翻 enabled").isFalse();

        JsonNode schema = fetch("/ops/actions/reconcile_coupon_quota/schema").get("data");
        assertThat(schema.path("lock_rule").asText())
                .as("lock_rule 的「补发/回收=NEEDS-API」与写口现形同源过期").doesNotContain("NEEDS-API");
    }

    @Test
    @DisplayName("M11 复算 11-1：退款结果查询已接真接口 ⇒ 不再是 needs_api，但通道未验 ⇒ ⛔ 翻 enabled")
    void m11RefundStatusRowMatchesTheBuiltQuery() throws Exception {
        JsonNode row = find(fetch("/ops/actions").get("data"), "reconcile_refund_status");
        assertThat(row).as("注册表必须有 reconcile_refund_status").isNotNull();
        assertThat(row.path("status").asText())
                .as("MO-D104-3a 真查询已接 ⇒ 不再是 needs_api").isEqualTo("candidate");
        assertThat(row.path("status_reason").asText())
                .as("界面直接上屏 ⇒ 不许再念「未实现」").doesNotContain("未实现");
        assertThat(row.path("impl_ref").asText())
                .as("impl_ref 不再标 NEEDS-API / 恒返回 null").doesNotContain("NEEDS-API").doesNotContain("恒返回 null");
        assertThat(row.path("lock_rule").asText())
                .as("lock_rule 不再挂 TODO(needs_api)").doesNotContain("TODO(needs_api)");
        assertThat(row.path("enabled").asBoolean())
                .as("通道未验 + 缺审批链端到端 ⇒ ⛔ 翻 enabled").isFalse();
    }

    @Test
    @DisplayName("M11 复算 11-2：退货处理已有事务 + 分目标态守卫 ⇒ 不再是 needs_guard，⛔ 翻 enabled")
    void m11HandleReturnRowMatchesThePatchedGuards() throws Exception {
        JsonNode row = find(fetch("/ops/actions").get("data"), "handle_return_apply");
        assertThat(row).as("注册表必须有 handle_return_apply").isNotNull();
        assertThat(row.path("status").asText())
                .as("D104-2c 事务 + 分目标态状态门已落 ⇒ 不再是 needs_guard").isEqualTo("candidate");
        assertThat(row.path("status_reason").asText())
                .as("界面直接上屏 ⇒ 不许再念「无事务、无状态 CAS」").doesNotContain("无事务").doesNotContain("无状态 CAS");
        assertThat(row.path("impl_ref").asText())
                .as("impl_ref 不再标 NEEDS-GUARD").doesNotContain("NEEDS-GUARD");
        assertThat(row.path("lock_rule").asText())
                .as("lock_rule 不再挂 TODO(needs_guard)").doesNotContain("TODO(needs_guard)");
        assertThat(row.path("enabled").asBoolean())
                .as("缺 HTTP 档 + 审批链端到端 ⇒ ⛔ 翻 enabled").isFalse();
    }

    @Test
    @DisplayName("M11 复算 11-3：收货已是条件更新 ⇒ 不再是 needs_guard；MO-A4 补执行件 + HTTP 档 ⇒ 翻 enabled")
    void m11ReceiveStatusRowMatchesThePatchedCas() throws Exception {
        JsonNode row = find(fetch("/ops/actions").get("data"), "reconcile_receive_status");
        assertThat(row).as("注册表必须有 reconcile_receive_status").isNotNull();
        assertThat(row.path("status").asText())
                .as("D104-2a 条件更新已落 ⇒ 不再是 needs_guard").isEqualTo("candidate");
        assertThat(row.path("status_reason").asText())
                .as("界面直接上屏 ⇒ 不许再念「无状态 CAS」").doesNotContain("无状态 CAS");
        assertThat(row.path("impl_ref").asText())
                .as("impl_ref 指向 MO-A4 执行件").contains("repairReceiveStatus");
        assertThat(row.path("lock_rule").asText())
                .as("lock_rule 不再挂 TODO(needs_guard)").doesNotContain("TODO(needs_guard)");
        assertThat(row.path("enabled").asBoolean())
                .as("MO-A4：执行件 + IT 三发制 + live HTTP 档四形状 ⇒ 翻 enabled（D104-1 先例）").isTrue();
    }

    @Test
    @DisplayName("M11 复算 11-4：后台软删已有已付款整批拒门 + CAS ⇒ 不再是 needs_guard，⛔ 翻 enabled")
    void m11RestoreVisibilityRowMatchesThePatchedGate() throws Exception {
        JsonNode row = find(fetch("/ops/actions").get("data"), "restore_order_visibility");
        assertThat(row).as("注册表必须有 restore_order_visibility").isNotNull();
        assertThat(row.path("status").asText())
                .as("D104-2b 状态门 + CAS 已落 ⇒ 不再是 needs_guard").isEqualTo("candidate");
        assertThat(row.path("status_reason").asText())
                .as("界面直接上屏 ⇒ 不许再念「任意状态可被删」").doesNotContain("任意状态");
        assertThat(row.path("impl_ref").asText())
                .as("impl_ref 不再标 NEEDS-GUARD").doesNotContain("NEEDS-GUARD");
        assertThat(row.path("lock_rule").asText())
                .as("lock_rule 不再挂 TODO(needs_guard)").doesNotContain("TODO(needs_guard)");
        assertThat(row.path("enabled").asBoolean())
                .as("缺 HTTP 档 + 审批链端到端 ⇒ ⛔ 翻 enabled").isFalse();
    }

    @Test
    @DisplayName("schema 口：参数契约逐字（schema_version/fields/preconditions/recovery_policy/lock_rule）")
    void schemaServesParamsContract() throws Exception {
        MvcResult r = mockMvc.perform(get("/ops/actions/reconcile_order_payment/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.name").value("reconcile_order_payment"))
                .andExpect(jsonPath("$.data.schema_version").value(1))
                .andExpect(jsonPath("$.data.fields.length()").value(2))
                .andExpect(jsonPath("$.data.fields[0].name").value("order_id"))
                .andExpect(jsonPath("$.data.fields[0].type").value("int"))
                .andExpect(jsonPath("$.data.fields[0].required").value(true))
                // 🔴 MO-M7r（7f-J）：契约补 `amount`（portal `OpsReconcileServiceImpl.readAmount` 读冻结快照的它；
                //    端到端 run 15 执行 `NOT_EFFECTIVE` 的根因即计划 params 缺它）
                .andExpect(jsonPath("$.data.fields[1].name").value("amount"))
                .andExpect(jsonPath("$.data.fields[1].type").value("decimal"))
                .andExpect(jsonPath("$.data.fields[1].scale").value(2))
                .andExpect(jsonPath("$.data.fields[1].required").value(true))
                .andExpect(jsonPath("$.data.preconditions.length()").value(5))
                .andReturn();
        JsonNode data = MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
        assertThat(data.path("recovery_policy").asText()).as("恢复策略非空").isNotBlank();
        assertThat(data.path("lock_rule").asText()).as("锁规则非空").isNotBlank();
    }

    @Test
    @DisplayName("未启用动作的 schema 也回显（L3 禁动作仍可读参数契约；空前置=合法形状）")
    void schemaOfDisabledActionStillReadable() throws Exception {
        mockMvc.perform(get("/ops/actions/close_refund_request/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.name").value("close_refund_request"))
                .andExpect(jsonPath("$.data.schema_version").value(1))
                .andExpect(jsonPath("$.data.fields.length()").value(2))
                .andExpect(jsonPath("$.data.fields[1].name").value("reason"))
                .andExpect(jsonPath("$.data.preconditions").isArray())
                .andExpect(jsonPath("$.data.preconditions.length()").value(0));
    }

    @Test
    @DisplayName("未注册动作 ⇒ 404 ACTION_NOT_FOUND（⛔ 不是空壳 200）")
    void unknownActionReads404() throws Exception {
        mockMvc.perform(get("/ops/actions/not_a_registered_action/schema"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("ACTION_NOT_FOUND"));
    }

    // ---------- 装载校验（fail-loud） ----------

    @Test
    @DisplayName("阳性对照：最小合法注册表可装载（下列负向格的失败只归因于那一处变异）")
    void minimalRegistryLoads() throws Exception {
        ActionRegistry registry = ActionRegistry.fromFile(fixture(registry(actionBlock("probe_action"))));
        assertThat(registry.list()).hasSize(1);
        assertThat(registry.list().get(0).get("name")).isEqualTo("probe_action");
        assertThat(registry.schema("probe_action")).isNotNull();
        assertThat(registry.schema("no_such_action")).isNull();
    }

    @Test
    @DisplayName("缺格 fail-loud：缺 recovery_policy ⇒ 装载即拒且指名")
    void missingFieldRefusesToLoad() throws Exception {
        String bad = actionBlock("probe_action")
                .replace("    recovery_policy: \"escalate_human\"\n", "");
        assertThatThrownBy(() -> ActionRegistry.fromFile(fixture(registry(bad))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("recovery_policy")
                .hasMessageContaining("probe_action");
    }

    @Test
    @DisplayName("重名 fail-loud：同名动作两条 ⇒ 装载即拒")
    void duplicateActionNameRefusesToLoad() throws Exception {
        String dup = actionBlock("probe_action") + actionBlock("probe_action");
        assertThatThrownBy(() -> ActionRegistry.fromFile(fixture(registry(dup))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("重名")
                .hasMessageContaining("probe_action");
    }

    @Test
    @DisplayName("impl_ref 空 fail-loud：置空该格 ⇒ 装载即拒")
    void blankImplRefRefusesToLoad() throws Exception {
        String bad = actionBlock("probe_action").replace("\"PortalPaymentDao.xml:14-22\"", "\"\"");
        assertThatThrownBy(() -> ActionRegistry.fromFile(fixture(registry(bad))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("impl_ref");
    }

    @Test
    @DisplayName("risk_level 越界 fail-loud：4 ⇒ 拒（取值范围 0..3）")
    void outOfRangeRiskLevelRefusesToLoad() throws Exception {
        String bad = actionBlock("probe_action").replace("risk_level: 2", "risk_level: 4");
        assertThatThrownBy(() -> ActionRegistry.fromFile(fixture(registry(bad))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("risk_level");
    }

    @Test
    @DisplayName("idempotency_scope 形状 fail-loud：单段且非 readonly ⇒ 拒")
    void illegalIdempotencyScopeRefusesToLoad() throws Exception {
        String bad = actionBlock("probe_action").replace("\"order:{order_id}:probe\"", "\"order_probe\"");
        assertThatThrownBy(() -> ActionRegistry.fromFile(fixture(registry(bad))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("idempotency_scope");
    }

    @Test
    @DisplayName("L3 硬闸：l3_forbidden 不许 enabled=true（同一夹具 enabled=false 可装载=阳性对照）")
    void l3ForbiddenCannotBeEnabled() throws Exception {
        String l3 = actionBlock("probe_action").replace("status: candidate", "status: l3_forbidden");
        assertThat(ActionRegistry.fromFile(fixture(registry(l3)))).as("enabled=false 时合法").isNotNull();
        String bad = l3.replace("enabled: false", "enabled: true");
        assertThatThrownBy(() -> ActionRegistry.fromFile(fixture(registry(bad))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("l3_forbidden");
    }

    // ---------- 夹具（合成最小注册表；负向格在该文本上做单点变异） ----------

    private static final String REGISTRY_HEADER = String.join("\n",
            "registry_version: 1",
            "domains:",
            "  A: 订单交易",
            "  B: 支付资金",
            "  C: 库存履约",
            "  D: 售后营销",
            "  E: 消息链路",
            "status_enum:",
            "  candidate: \"c\"",
            "  demo: \"d\"",
            "  needs_guard: \"ng\"",
            "  needs_api: \"na\"",
            "  readonly: \"ro\"",
            "  awaiting_user: \"au\"",
            "  l3_forbidden: \"l3\"",
            "actions:",
            "");

    private static String actionBlock(String name) {
        return String.join("\n",
                "  - action_id: " + name,
                "    domain: A",
                "    target_object: \"oms_order.id\"",
                "    params_schema:",
                "      schema_version: 1",
                "      fields: [ {name: order_id, type: int, min: 1, required: true} ]",
                "    risk_level: 2",
                "    idempotency_scope: \"order:{order_id}:probe\"",
                "    preconditions: [\"订单存在\"]",
                "    lock_rule: \"锁 oms_order 行\"",
                "    approval_required: true",
                "    recovery_policy: \"escalate_human\"",
                "    verifier: \"重读 status=1\"",
                "    impl_ref: \"PortalPaymentDao.xml:14-22\"",
                "    enabled: false",
                "    status: candidate",
                "    status_reason: \"IT 探针动作\"",
                "");
    }

    private static String registry(String... blocks) {
        return REGISTRY_HEADER + String.join("", blocks);
    }

    private static Path fixture(String content) throws Exception {
        Path dir = Path.of("target", "it-actions");
        Files.createDirectories(dir);
        Path file = dir.resolve("reg-" + UUID.randomUUID().toString().substring(0, 8) + ".yaml");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }
}
