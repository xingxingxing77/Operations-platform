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
 * 运维动作（四态 + 迟响应）跨服务编排链的结构检查（不启动容器，属于默认测试 {@code mvn -o test}）。
 *
 * <p>结构约束：mall-admin 与 mall-portal 是两个互不依赖的 Maven 模块，一个测试类的 classpath 里
 * 只有一侧的应用类，因此写不出"同一个测试里真跨两个服务"的集成测试；强行拼合只能把另一侧换成桩，
 * 结论仍是分侧成立，只是换了个说法。
 *
 * <p>因此本测试采用当前可行的最强形态：把编排链拆成四段，逐段确认对应的验证方法（测试类#方法）仍然存在，
 * 并额外固定编排成立的前提——执行授权只在一处判定。
 *
 * <p>编排链（"恢复时先接管 → 迟到的 portal 请求返回 409 且零写入"）：
 * <ol>
 *   <li>admin 侧：响应丢失 ⇒ 进入 RECOVERING（{@code OpsRepairGatewayIT.lostResponseEntersRecovering…}）；</li>
 *   <li>admin 侧：恢复扫描领取过期的 EXECUTING（接管即把 fence 前进），迟到的原请求直接拿终态、不重放
 *       （{@code OpsRepairGatewayIT.recoveryScanClaimsExpiredExecuting…}）；</li>
 *   <li>portal 侧：授权核对失败（fence 不符）⇒ 返回 409 {@code EXECUTION_NOT_AUTHORIZED}，订单/回执零变化
 *       （{@code OpsReconcileIT.fenceMismatchIsNotAuthorized}）；</li>
 *   <li>中间的调用线：admin 经真实 HTTP 调 portal、收到 409 契约响应时，解码成
 *       {@code ContractRejectionException}（而非"响应丢失"）——
 *       {@code PortalOpsClientFeignWiringIT.realHttp409BecomesContractRejection}。</li>
 * </ol>
 *
 * <p>本测试只保证"链路各段仍在 + 授权单点"，不替代端到端验证（后者需要同时启动两个服务与容器跑一遍）。
 *
 * <p>反向自检：若给 admin 侧也加上 {@code CALL ops_lock_execution_auth}（授权变成两套），第二个测试失败；
 * 若删掉 portal 侧那段 409 的验证，第一个测试失败。
 */
class OpsCrossServiceChainLedgerTest {

    /** 编排链的一段证据：(测试类简单名, 方法名)。按方法签名 {@code void <方法名>(} 匹配，不用 @DisplayName（展示文案可能改）。 */
    private record Segment(String className, String method) {
    }

    // 用 List 不用 Map：前两段同属 OpsRepairGatewayIT，Map 的 key 相同会互相覆盖。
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
                "mall-portal/src/main/java/com/dev/mall/portal/ops/service/impl/OpsReconcileServiceImpl.java"),
                StandardCharsets.UTF_8);
        assertThat(portal)
                .as("portal 侧必须真的 CALL `ops_lock_execution_auth`（DEFINER 过程，FOR UPDATE 锁执行行 + 五项核对）")
                .contains(AUTH_CALL);

        // 负向断言：admin 侧不许自己再校验一份——两套授权判定必然漂移，且 admin 那份拿不到 FOR UPDATE 的锁语义
        String admin = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairGateway.java"),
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
                "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairGateway.java"),
                StandardCharsets.UTF_8);
        String portal = Files.readString(root.resolve(
                "mall-portal/src/main/java/com/dev/mall/portal/ops/service/impl/OpsReconcileServiceImpl.java"),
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
            if (Files.exists(cur.resolve("pom.xml"))
                    && Files.exists(cur.resolve("mall-portal/src/main/java"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        fail("找不到仓根（往上 6 层都没有 pom.xml + mall-portal/src/main/java）");
        return null;
    }
}
