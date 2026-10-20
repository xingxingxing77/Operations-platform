package com.dev.mall.it;

import com.dev.mall.component.OpsRepairGateway;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R4 · 五枚 P2 的**无容器**判据（B-08 / B-09 / B-10 / B-13；B-11 的判据在 `OpsRepairGatewayIT` 组18）。
 *
 * <p>为什么拆成两种口径：
 * <ul>
 *   <li>B-08 是纯函数 ⇒ 直接调真身（反射私有静态方法），三种 SQLState/vendorCode 组合逐格钉；</li>
 *   <li>B-09 / B-10 / B-13 的落点在带 DB 的调用链上（审计 detail / 前置 409 / 逐条隔离），
 *       无容器只能钉**源码形状**（剥注释后扫描）；⚠️ 这类闸只证"写法在"，⛔ 不冒充 live 读数。</li>
 * </ul>
 */
class OpsGatewayR4GuardTest {

    private static final String GATEWAY =
            "mall-admin/src/main/java/com/dev/mall/component/OpsRepairGateway.java";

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

    /** 去掉 `//` 行注释与块注释 —— 否则"注释掉的旧写法"会让闸恒真（R1 变异刀 C 的教训）。 */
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

    // ---------------- B-08 ----------------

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
        // 1452 外键失败 / 1048 非空 / 3819 check —— 三种都属 23xxx 族，原实现 startsWith("23") 会把它们
        // 一律当"并发同计划"，于是把真实写入错误静默改写成了"幂等命中 / 返回已有执行"。
        assertThat(duplicateKey(new SQLException("fk", "23000", 1452)))
                .as("外键失败不是并发").isFalse();
        assertThat(duplicateKey(new SQLException("not null", "23000", 1048)))
                .as("非空约束失败不是并发").isFalse();
        assertThat(duplicateKey(new SQLException("check", "HY000", 3819)))
                .as("check 约束失败不是并发").isFalse();
        assertThat(duplicateKey(new SQLException("deadlock", "40001", 1213)))
                .as("死锁不是并发同计划").isFalse();
    }

    // ---------------- B-10 ----------------

    @Test
    void missingTargetIdIsRejectedBeforeTheExecutionRowIsCreated() throws Exception {
        String src = gatewaySource();
        // 🔴 只查字符串会恒真（`if (false) { … OPS_TARGET_ID_MISSING … }` 也命中 —— 首刀实测踩到）；
        //    而按第一个 `if (orderId == null) {` 定位会落到**赋值分支**（relation_id / sku_id / …）——
        //    本闸要找的是「不赋值、直接拒」那一个，所以逐个扫、挑分支体里没有 `orderId = parseLong` 的。
        String guardBranch = null;
        int from = 0;
        while (true) {
            int cond = src.indexOf("if (orderId == null) {", from);
            if (cond < 0) {
                break;
            }
            String branch = src.substring(cond, Math.min(src.length(), cond + 400));
            if (!branch.contains("orderId = parseLong")) {
                guardBranch = branch;
                break;
            }
            from = cond + 1;
        }
        assertThat(guardBranch).as("找不到「目标主键全缺 ⇒ 直接拒」的分支 —— 说明前置 409 被摘了（order_id 又会落 0）")
                .isNotNull();
        assertThat(guardBranch)
                .as("该分支体里必须返回 OPS_TARGET_ID_MISSING：" + guardBranch)
                .contains("OPS_TARGET_ID_MISSING")
                .contains("return Outcome.failure");
        assertThat(src)
                .as("insertExecution 不许再把 null 兜成 0（那正是 order_id 落 0 的产地）")
                .doesNotContain("orderId == null ? 0L : orderId");
        int guard = src.indexOf("OPS_TARGET_ID_MISSING");
        int insert = src.indexOf("ps.setLong(3, orderId)");
        assertThat(guard).as("前置拒绝必须在写执行行之前（否则 409 与落 0 并存）").isLessThan(insert);
    }

    // ---------------- B-13 ----------------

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

    // ---------------- B-09 ----------------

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
