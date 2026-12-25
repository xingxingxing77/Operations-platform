package com.dev.mall.it;

import com.dev.mall.admin.ops.repair.OpsRepairGateway;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OpsRepairGateway} 的无容器守卫测试：不启动数据库，要么直接调纯函数，要么对源码做形状扫描。
 *
 * <p>为什么拆成两种测法：
 * <ul>
 *   <li>判断 SQLState/vendorCode 是否算重复键是纯函数 ⇒ 通过反射直接调私有静态方法，逐个组合验证；</li>
 *   <li>审计留痕、目标主键前置拒绝、恢复循环的逐条异常隔离都落在带数据库的调用链上，
 *       无容器环境只能检查源码里相应写法仍然存在（剥掉注释后扫描）。这类断言只证明「写法在」，
 *       不能代替运行时验证，端到端行为由 {@code OpsRepairGatewayIT} 覆盖。</li>
 * </ul>
 */
class OpsGatewayR4GuardTest {

    private static final String GATEWAY =
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairGateway.java";

    private static String gatewaySource() throws Exception {
        Path target = null;
        for (Path candidate : java.util.List.of(Path.of(GATEWAY),
                Path.of("..").resolve(GATEWAY).normalize())) {
            if (Files.isRegularFile(candidate)) {
                target = candidate;
                break;
            }
        }
        assertThat(target).as("找不到 OpsRepairGateway.java（cwd="
                + Path.of(".").toAbsolutePath() + "）").isNotNull();
        return stripComments(Files.readString(target, StandardCharsets.UTF_8));
    }

    /** 去掉 {@code //} 行注释与块注释：否则被注释掉的旧写法也会被扫描命中，让断言恒真。 */
    private static String stripComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inBlock = false;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (inBlock) {
                if (!trimmed.contains("*/")) {
                    out.append('\n');
                    continue;
                }
                inBlock = false;
            }
            if (trimmed.startsWith("//") || trimmed.startsWith("*")) {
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

    // ---------------- 重复键判定：isDuplicateKey ----------------

    private static boolean duplicateKey(SQLException e) {
        Boolean hit = ReflectionTestUtils.invokeMethod(OpsRepairGateway.class, "isDuplicateKey", e);
        return Boolean.TRUE.equals(hit);
    }

    @Test
    void onlyMysql1062CountsAsDuplicateKey() {
        assertThat(duplicateKey(new SQLException("dup", "23000", 1062)))
                .as("UNIQUE(plan_id) 撞车 = 1062 ⇒ 必须认作并发同计划").isTrue();
    }

    @Test
    void otherIntegrityViolationsAreNotTreatedAsConcurrency() {
        // 1452 外键失败 / 1048 非空 / 3819 check 都属 23xxx 族：旧实现用 startsWith("23") 判断，
        // 会把它们一律当“并发同计划”，把真实写入错误静默当成幂等命中返回。
        assertThat(duplicateKey(new SQLException("fk", "23000", 1452)))
                .as("外键失败不是并发").isFalse();
        assertThat(duplicateKey(new SQLException("not null", "23000", 1048)))
                .as("非空约束失败不是并发").isFalse();
        assertThat(duplicateKey(new SQLException("check", "HY000", 3819)))
                .as("check 约束失败不是并发").isFalse();
        assertThat(duplicateKey(new SQLException("deadlock", "40001", 1213)))
                .as("死锁不是并发同计划").isFalse();
    }

    // ---------------- 目标主键前置拒绝 ----------------

    @Test
    void missingTargetIdIsRejectedBeforeTheExecutionRowIsCreated() throws Exception {
        String src = gatewaySource();
        // 只查字符串是否出现会恒真（if (false) { … OPS_TARGET_ID_MISSING … } 也命中）；
        // 而按第一个 if (orderId == null) 定位会落到赋值兜底分支（relation_id / sku_id 等）。
        // 这里要找的是“不赋值、直接拒”的分支，所以从 OPS_TARGET_ID_MISSING 回溯到它所在的 if。
        int reject = src.indexOf("OPS_TARGET_ID_MISSING");
        assertThat(reject).as("找不到「目标主键全缺 ⇒ 直接拒」的落点 —— 说明前置 409 被摘了（order_id 又会落 0）")
                .isGreaterThanOrEqualTo(0);
        int cond = src.lastIndexOf("if (", reject);
        assertThat(cond).as("OPS_TARGET_ID_MISSING 没有包在 if 分支里").isGreaterThanOrEqualTo(0);
        String condition = src.substring(cond, src.indexOf(") {", cond) + 1);
        assertThat(condition)
                .as("该分支的条件必须仍是「目标主键为空 ⇒ 拒」：" + condition)
                .contains("orderId == null")
                // 前置条件必须带上 declaresSingleTarget(...)：无条件的前置会把没有单目标的批量动作
                //    （sweep 只有 batch_limit / replay 只有 limit）也一律 409 拒掉。
                .contains("declaresSingleTarget(actionRegistry.schema(action))");
        assertThat(src)
                .as("insertExecution 不许再把 null 兜成 0（那正是 order_id 落 0 的产地）；批量动作走具名 sentinel")
                .doesNotContain("orderId == null ? 0L : orderId")
                .contains("orderId == null ? NO_SINGLE_TARGET_ID : orderId")
                .contains("ps.setLong(3, targetId)");
        int insert = src.indexOf("ps.setLong(3, targetId)");
        assertThat(reject).as("前置拒绝必须在写执行行之前（否则 409 与落 0 并存）").isLessThan(insert);
    }

    @Test
    void targetlessBatchActionsAreNotSubjectToTheTargetIdGuard() {
        // 注册表两条批量动作的 params_schema.fields（与 document/ops/actions.yaml 一致）：
        // 只有 batch_limit / limit，没有单目标字段，目标主键前置对它们不适用。
        assertThat(declaresSingleTarget(schema("batch_limit")))
                .as("run_timeout_cancel_sweep 只有 batch_limit ⇒ ⛔ 套目标主键前置").isFalse();
        assertThat(declaresSingleTarget(schema("limit")))
                .as("replay_es_sync_failure 只有 limit ⇒ ⛔ 套目标主键前置").isFalse();
        // 正向对照：声明了单目标的动作仍必须受前置约束（order_id 之外的键也逐个验证，防止实现只认一种）
        for (String key : new String[]{"order_id", "relation_id", "sku_id", "coupon_id", "apply_id"}) {
            assertThat(declaresSingleTarget(schema(key)))
                    .as("声明了 " + key + " 的动作必须仍受目标主键前置约束").isTrue();
        }
        assertThat(declaresSingleTarget(null)).as("未注册（schema=null）⇒ 不适用（由「未注册」闸兜底）").isFalse();
    }

    private static java.util.Map<String, Object> schema(String... fieldNames) {
        java.util.List<java.util.Map<String, Object>> fields = new java.util.ArrayList<>();
        for (String name : fieldNames) {
            fields.add(java.util.Map.of("name", name, "type", "int", "required", true));
        }
        return java.util.Map.of("fields", fields);
    }

    private static boolean declaresSingleTarget(java.util.Map<String, Object> schema) {
        Boolean hit = ReflectionTestUtils.invokeMethod(OpsRepairGateway.class, "declaresSingleTarget", schema);
        return Boolean.TRUE.equals(hit);
    }

    // ---------------- 恢复循环逐条隔离 ----------------

    @Test
    void recoveryLoopIsolatesPerCandidateFailures() throws Exception {
        String src = gatewaySource();
        int head = src.indexOf("public int recoverExpired(");
        assertThat(head).as("找不到 recoverExpired（锚点过期）").isGreaterThanOrEqualTo(0);
        int end = src.indexOf("/** 对单条执行做复查收口", head);
        String body = src.substring(head, end < 0 ? src.length() : end);
        assertThat(body)
                .as("逐条隔离：单条抛异常不许中断整轮（否则后面的候选本轮全部不处理，日志只说「领取 0 条」）")
                .contains("for (Object[] row : candidates)")
                .contains("try {")
                .contains("catch (RuntimeException");
    }

    // ---------------- 审计留痕：客户端幂等键 ----------------

    @Test
    void clientIdempotencyKeyIsRecordedInTheAttemptAudit() throws Exception {
        String src = gatewaySource();
        assertThat(src)
                .as("请求头那枚键必须留痕（原实现收下就丢 ⇒ 排障时对不上调用方的重试）")
                .contains("client_idempotency_key")
                .contains("idempotencyKey == null ? \"\" : idempotencyKey");
        assertThat(src)
                .as("业务幂等键仍由服务端生成（⛔ 客户端不可改号）")
                .contains("\"idempotency_key\", serviceKey");
    }
}
