package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsActionConsistency;
import com.dev.mall.admin.ops.repair.OpsRepairGateway;

import com.dev.mall.admin.ops.repair.OpsRepairVerifier;

import com.dev.mall.admin.ops.repair.ActionRegistry;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Timestamp;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 动作注册表与执行器/验证器的构建期一致性断言（2026-11-01 批④）。
 *
 * <p>不起容器：真 yaml + 真网关分派表（构造入参传 null，分派表构建不解引用依赖）+
 * 真验证器分派表（注入桩 Readings）。正例证明真仓数据当前全接线；负例逐项证明断言有牙。
 */
class OpsActionConsistencyTest {

    private static Path registryFile() {
        Path here = Paths.get("").toAbsolutePath().normalize();
        for (Path candidate : List.of(here.resolve("../document/ops/actions.yaml").normalize(),
                here.resolve("document/ops/actions.yaml"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 document/ops/actions.yaml（cwd=" + here + "）");
    }

    /** 真仓三件套：真 yaml + 真网关执行器集 + 真验证器集。 */
    private record Real(Set<String> executors, Set<String> verifiable) {
    }

    /** 全返回 null/零的 Readings 桩（javap 全量方法表核对）：一致性断言只读分派表键集，不解引用读数。 */
    private static final class NullReadings implements OpsRepairVerifier.Readings {
        @Override public Long orderStatus(long orderId) { return null; }
        @Override public Timestamp paymentTime(long orderId) { return null; }
        @Override public Integer payType(long orderId) { return null; }
        @Override public long activeRefundCount(long orderId) { return 0L; }
        @Override public long receiptCount(String idempotencyKey) { return 0L; }
        @Override public long auditCount(long executionId) { return 0L; }
        @Override public long unreturnedCouponCount(long orderId) { return 0L; }
        @Override public java.util.Map<String, Object> couponQuotaState(long orderId) { return java.util.Map.of(); }
        @Override public java.util.Map<String, Object> orderVisibilityState(long orderId) { return java.util.Map.of(); }
        @Override public java.util.Map<String, Object> returnApplyState(long applyId) { return java.util.Map.of(); }
        @Override public java.util.Map<String, Object> refundStatusState(long applyId) { return java.util.Map.of(); }
        @Override public java.util.Map<String, Object> refundExecutionState(long executionId) { return java.util.Map.of(); }
        @Override public Integer seckillRedisRemaining(long seckillGoodsId) { return null; }
        @Override public Integer seckillDbRemaining(long seckillGoodsId) { return null; }
        @Override public long seckillReconcileAuditCount(long seckillGoodsId) { return 0L; }
        @Override public long esSyncPendingCount(long executionId) { return 0L; }
        @Override public java.util.List<Long> esSyncResolvedProductIds(long executionId) { return List.of(); }
        @Override public java.util.Set<Long> esExistingDocIds(java.util.List<Long> productIds) { return java.util.Set.of(); }
        @Override public Timestamp executionCreateTime(long executionId) { return null; }
        @Override public Integer normalOrderOvertime() { return null; }
        @Override public long overdueUnclosedOrderCount(Timestamp boundary) { return 0L; }
        @Override public Integer stockLockStock(long skuId) { return null; }
        @Override public long stockInflight(long skuId) { return 0L; }
        @Override public java.util.Map<String, Object> orderReceiveState(long orderId) { return java.util.Map.of(); }
        @Override public java.util.List<Long> orderItemSkus(long orderId) { return List.of(); }
        @Override public Integer protectedEvidenceLockStock(long skuId) { return null; }
    }

    private static Real real() {
        ActionRegistry registry = ActionRegistry.fromFile(registryFile());
        OpsRepairVerifier verifier = new OpsRepairVerifier(new NullReadings());
        OpsRepairGateway gateway = new OpsRepairGateway(
                null, verifier, null, registry, null, null, null, null,
                30, 90, 300L, 300L, "test-secret");
        return new Real(gateway.executorActions(), verifier.verifiableActions());
    }

    @Test
    void real_registry_is_fully_wired_and_run_passes() {
        ActionRegistry registry = ActionRegistry.fromFile(registryFile());
        Real real = real();
        // 正例：真仓数据当前全接线——enabled 且非 readonly 的动作都有执行器与验证器
        assertThat(OpsActionConsistency.check(registry, real.executors(), real.verifiable())).isEmpty();

        // 端到端：网关 run()（启动钩子）对真数据放行——不抛即过
        OpsRepairGateway gateway = new OpsRepairGateway(
                null, new OpsRepairVerifier(new NullReadings()), null, registry, null, null, null, null,
                30, 90, 300L, 300L, "test-secret");
        gateway.run(null);
    }

    @Test
    void missing_executor_fails_startup() {
        ActionRegistry registry = ActionRegistry.fromFile(registryFile());
        Real real = real();
        String victim = real.executors().iterator().next();
        Set<String> broken = new java.util.LinkedHashSet<>(real.executors());
        broken.remove(victim);
        List<String> problems = OpsActionConsistency.check(registry, broken, real.verifiable());
        assertThat(problems).anyMatch(p -> p.contains("缺执行器") && p.contains(victim));
    }

    @Test
    void missing_verifier_fails_startup() {
        ActionRegistry registry = ActionRegistry.fromFile(registryFile());
        Real real = real();
        String victim = real.verifiable().iterator().next();
        Set<String> broken = new java.util.LinkedHashSet<>(real.verifiable());
        broken.remove(victim);
        List<String> problems = OpsActionConsistency.check(registry, real.executors(), broken);
        assertThat(problems).anyMatch(p -> p.contains("缺验证器") && p.contains(victim));
    }

    @Test
    void readonly_action_with_executor_is_rejected() {
        ActionRegistry registry = ActionRegistry.fromFile(registryFile());
        Real real = real();
        // flag_low_stock 是 readonly 格（可检测不执行）：给它配执行器 = 违约
        Set<String> broken = new java.util.LinkedHashSet<>(real.executors());
        broken.add("flag_low_stock");
        List<String> problems = OpsActionConsistency.check(registry, broken, real.verifiable());
        assertThat(problems).anyMatch(p -> p.contains("readonly") && p.contains("flag_low_stock"));
    }

    @Test
    void orphan_executor_name_is_rejected() {
        ActionRegistry registry = ActionRegistry.fromFile(registryFile());
        Real real = real();
        Set<String> broken = new java.util.LinkedHashSet<>(real.executors());
        broken.add("no_such_action");
        List<String> problems = OpsActionConsistency.check(registry, broken, real.verifiable());
        assertThat(problems).anyMatch(p -> p.contains("未注册") && p.contains("no_such_action"));
    }

    @Test
    void run_refuses_to_start_when_registry_drifts() throws Exception {
        // 端到端变异床：把真 yaml 里一条 enabled 动作改名（模拟改名残留）⇒ 启动钩子必须当场拒绝
        String yaml = Files.readString(registryFile());
        String drifted = yaml.replace("- action_id: reconcile_receive_status",
                "- action_id: renamed_receive_status");
        assertThat(drifted).isNotEqualTo(yaml);
        Path tmp = Files.createTempFile("ops-actions-drift", ".yaml");
        Files.writeString(tmp, drifted);
        try {
            ActionRegistry registry = ActionRegistry.fromFile(tmp);
            Real real = real();
            OpsRepairGateway gateway = new OpsRepairGateway(
                    null, new OpsRepairVerifier(new NullReadings()), null, registry, null, null, null, null,
                    30, 90, 300L, 300L, "test-secret");
            assertThatThrownBy(() -> gateway.run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("拒绝启动")
                    .hasMessageContaining("renamed_receive_status");
            assertThat(OpsActionConsistency.check(registry, real.executors(), real.verifiable()))
                    .isNotEmpty();
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
