package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * MO-WRAP-R2②：「四态 + 迟响应」的**跨服务编排证据链闸**（无容器，跑在默认门禁 {@code mvn -o test} 里）。
 *
 * <p>🔴 <b>先说清一条结构事实（⛔ 别以为本闸在偷懒）</b>：仓里<b>做不出一条"同一个测试里真跨两个服务"的 IT</b> ——
 * Maven 模块隔离（`mall-admin` 不依赖 `mall-portal`，反之亦然），一个测试类的 classpath 里只有一侧的应用类。
 * 所以清单里"缺一条跨服务编排 IT"这条，**不是排期问题，是结构约束**；硬造出来的"跨服务 IT"只能是把
 * 另一侧换成一枚桩 —— 那又退回"分侧证据"，只是换了个名字。
 *
 * <p>因此本闸做的是能做的那个最强形态：把编排拆成**四段**，逐段钉住"证据在哪一格的哪个方法里"，
 * 并额外钉住**编排之所以成立的那一条前提** —— 授权判据单点。
 *
 * <p>编排链（"恢复先夺权 → 迟到 portal 请求 409 零写"）：
 * <ol>
 *   <li>① admin 侧：响应丢失 ⇒ 进 RECOVERING（`OpsRepairGatewayIT.lostResponseEntersRecovering…`）；</li>
 *   <li>② admin 侧：恢复扫描领取过期 EXECUTING（**夺权 = fence 前进**），<b>迟到的原请求拿终态而不回放</b>
 *       （`OpsRepairGatewayIT.recoveryScanClaimsExpiredExecuting…`）；</li>
 *   <li>③ portal 侧：授权过程核对失败（fence 不符）⇒ **409 `EXECUTION_NOT_AUTHORIZED` 且订单/回执零变化**
 *       （`OpsReconcileIT.fenceMismatchIsNotAuthorized`）；</li>
 *   <li>④ 中间那根线：admin 真发 HTTP 打 portal 的 409 契约信封 ⇒ 解成 {@code ContractRejectionException}
 *       （⛔ 不是"响应丢失"）—— `PortalOpsClientFeignWiringIT.realHttp409BecomesContractRejection`。</li>
 * </ol>
 *
 * <p>🔴 <b>本闸钉的是"链还在 + 授权单点"，⛔ 不是"业务已闭环"</b>：真闭环要 D 档起两服务 + 容器跑一遍
 * （属"真起"档，需服务栈）。⛔ 拿本闸冒充端到端读数。
 *
 * <p>变异靶：给 admin 也加一份 {@code CALL ops_lock_execution_auth}（= 两套判据）⇒ 第 2 格红；
 * 删掉 portal 那格 409 ⇒ 第 1 格红。
 */
class OpsCrossServiceChainLedgerTest {

    /** 一段证据：(类简单名, 方法名)。闸按 `void <方法名>(` 找，⛔ 按 @DisplayName 找 —— 那句话会改。 */
    private record Segment(String className, String method) {
    }

    // 🔴 用 List 不用 Map：① 与 ② 同属 OpsRepairGatewayIT，Map 后写会顶掉先写（这坑一步就踩到了）。
    private static final List<Segment> CHAIN = List.of(
            new Segment("OpsRepairGatewayIT", "lostResponseEntersRecoveringAndRecoversWithoutSecondSideEffect"),
            new Segment("OpsRepairGatewayIT", "recoveryScanClaimsExpiredExecutingAndLateRequestReturnsTerminalState"),
            new Segment("OpsReconcileIT", "fenceMismatchIsNotAuthorized"),
            new Segment("PortalOpsClientFeignWiringIT", "realHttp409BecomesContractRejection"));

    /** 授权过程的调用形状（portal 侧必须有、admin 侧生产代码必须没有）。 */
    private static final String AUTH_CALL = "{call ops_lock_execution_auth";

    @Test
    void everyChainSegmentStillHasItsCell() throws Exception {
        Path root = findRoot();
        List<String> missing = new ArrayList<>();
        for (Segment seg : CHAIN) {
            Path p = findTestFile(root, seg.className());
            if (p == null) {
                missing.add(seg.className() + "（类不存在）");
                continue;
            }
            String src = Files.readString(p, StandardCharsets.UTF_8);
            if (!src.contains("void " + seg.method() + "(")) {
                missing.add(seg.className() + "#" + seg.method() + "（方法不存在）");
            }
        }
        assertThat(missing)
                .as("跨服务编排的四段证据不全（类或方法被删/改名）。⛔ 直接删本闸 —— "
                        + "先读本类头注：这条链是「夺权 → 迟到 409 零写 → 契约解码」三侧拼起来的，"
                        + "少一段就等于没证")
                .isEmpty();
    }

    @Test
    void authorizationJudgementIsSinglePointedOnPortal() throws Exception {
        Path root = findRoot();
        String portal = Files.readString(root.resolve(
                "mall-portal/src/main/java/com/dev/mall/portal/service/impl/OpsReconcileServiceImpl.java"),
                StandardCharsets.UTF_8);
        assertThat(portal)
                .as("portal 侧必须真的 CALL `ops_lock_execution_auth`（DEFINER 过程，FOR UPDATE 锁执行行 + 五项核对）")
                .contains(AUTH_CALL);

        // 🔴 负向：admin 侧**不许**自己再校验一份 —— 两套判据必然漂移，且 admin 那份拿不到 FOR UPDATE 的锁语义
        String admin = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/component/OpsRepairGateway.java"),
                StandardCharsets.UTF_8);
        assertThat(admin)
                .as("admin 侧出现了授权过程的调用 ⇒ 授权判据变成两套（admin 自己校验一份 + portal 再校验一份）。"
                        + "定界：授权单点在 portal 的受控口，admin 只经 Feign 调用、不复制判据")
                .doesNotContain(AUTH_CALL);
    }

    @Test
    void bothSidesAgreeOnTheExecutionRow() throws Exception {
        Path root = findRoot();
        String admin = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/component/OpsRepairGateway.java"),
                StandardCharsets.UTF_8);
        String portal = Files.readString(root.resolve(
                "mall-portal/src/main/java/com/dev/mall/portal/service/impl/OpsReconcileServiceImpl.java"),
                StandardCharsets.UTF_8);
        // 夺权（admin 改 fence）与校验（portal 核 fence）必须落在同一张表上，否则"409"只是各自家的说法
        assertThat(admin).as("admin 侧要读写执行记录行").contains("ops_repair_execution");
        assertThat(portal).as("portal 侧要读同一张执行记录行").contains("ops_repair_execution");
    }

    // ------------------------------------------------------------------

    private static Path findTestFile(Path root, String simpleName) throws IOException {
        for (String mod : List.of("mall-admin", "mall-portal", "mall-search", "mall-gateway")) {
            Path base = root.resolve(mod + "/src/test/java");
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (var s = Files.walk(base, 12)) {
                Path hit = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().equals(simpleName + ".java"))
                        .findFirst().orElse(null);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    private static Path findRoot() {
        Path cur = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && cur != null; i++) {
            if (Files.exists(cur.resolve("Plan1/00-施工总纲.md"))
                    && Files.exists(cur.resolve("mall-portal/src/main/java"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        fail("找不到仓根（往上 6 层都没有 Plan1/00-施工总纲.md + mall-portal/src/main/java）");
        return null;
    }
}
