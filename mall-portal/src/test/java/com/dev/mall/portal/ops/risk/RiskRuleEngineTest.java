package com.dev.mall.portal.ops.risk;

import com.dev.mall.model.UmsMember;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 秒杀风控规则引擎 {@link RiskRuleEngine} 的单元测试。
 *
 * <p>引擎是纯函数：不起 Spring、不连数据库、不碰 Redis，因此随 {@code mvn -o test} 默认执行。
 * 命中规则后的端到端效果（秒杀请求被拦截且通行证未被消费）由集成测试覆盖，不在本类范围。
 */
class RiskRuleEngineTest {

    private static final String GOOD_KEY = "9f1c4a2e77b04d1e8a3c5f6d0b2a4c6e";

    @Test
    void normalMemberAndNormalKeyPasses() {
        RiskRuleEngine.Verdict v = RiskRuleEngine.evaluate(
                new RiskRuleEngine.Context(member(1), GOOD_KEY));
        assertFalse(v.hit(), "正常会员 + 正常幂等键不该命中任何规则");
        assertNull(v.getRuleCode());
        assertNull(v.getAction());
    }

    @Test
    void disabledMemberIsBlocked() {
        RiskRuleEngine.Verdict v = RiskRuleEngine.evaluate(
                new RiskRuleEngine.Context(member(0), GOOD_KEY));
        assertTrue(v.hit());
        assertTrue(v.blocked());
        assertEquals(RiskRuleEngine.RULE_MEMBER_DISABLED, v.getRuleCode());
        assertEquals(2, v.getRiskLevel());
    }

    @Test
    void nullStatusCountsAsAbnormal() {
        // 语义与登录处那句 !Integer.valueOf(1).equals(status) 同源：null 也进不了正常态
        UmsMember m = new UmsMember();
        m.setId(7L);
        RiskRuleEngine.Verdict v = RiskRuleEngine.evaluate(new RiskRuleEngine.Context(m, GOOD_KEY));
        assertEquals(RiskRuleEngine.RULE_MEMBER_DISABLED, v.getRuleCode());
    }

    @Test
    void oddIdempotencyKeyIsObservedNotBlocked() {
        RiskRuleEngine.Verdict v = RiskRuleEngine.evaluate(
                new RiskRuleEngine.Context(member(1), "key with spaces & 中文"));
        assertTrue(v.hit());
        assertFalse(v.blocked(), "形态可疑只许观察，拦了会误伤正常客户端");
        assertEquals(RiskRuleEngine.RULE_IDEMPOTENCY_KEY_SHAPE, v.getRuleCode());
        assertEquals(RiskRuleEngine.ACTION_OBSERVE, v.getAction());
        assertEquals(0, v.getRiskLevel());
    }

    @Test
    void blockWinsOverObserve() {
        // 两条都命中时，block 的那条说了算（规则表顺序即优先级）
        RiskRuleEngine.Verdict v = RiskRuleEngine.evaluate(
                new RiskRuleEngine.Context(member(0), "bad key!"));
        assertTrue(v.blocked());
        assertEquals(RiskRuleEngine.RULE_MEMBER_DISABLED, v.getRuleCode());
    }

    @Test
    void nullContextDoesNotBlowUp() {
        assertFalse(RiskRuleEngine.evaluate(null).hit());
    }

    @Test
    void engineStaysPureAndLocal() throws Exception {
        // 结构性约束：RiskRuleEngine 的 import 里不许出现任何数据库、网络、缓存或序列化相关的包。
        //    它挂在秒杀的热路径上 —— 引擎自己先出问题，比拦不住风险更糟。
        //    只检查 import 行：源码 Javadoc 里写着"不碰 Redis"只是说明，不构成依赖。
        java.nio.file.Path src = java.nio.file.Paths.get(
                "src/main/java/com/dev/mall/portal/ops/risk/RiskRuleEngine.java");
        assertThat(src.toFile()).as("相对路径要能解析到源码（surefire 的 CWD = 模块根）").exists();
        java.util.List<String> imports = java.nio.file.Files.readAllLines(src).stream()
                .filter(l -> l.startsWith("import "))
                .collect(java.util.stream.Collectors.toList());
        assertThat(imports).isNotEmpty();
        assertThat(imports).noneMatch(l -> l.contains("java.sql") || l.contains("java.net")
                || l.contains("redis") || l.contains("http") || l.contains("jackson"));
    }

    private static UmsMember member(int status) {
        UmsMember m = new UmsMember();
        m.setId(1L);
        m.setStatus(status);
        return m;
    }
}
