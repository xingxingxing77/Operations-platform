package com.dev.mall.portal.risk;

import com.dev.mall.model.UmsMember;

import java.util.regex.Pattern;

/**
 * A6.1 的 <b>半 B：秒杀拦截用的本地规则引擎</b>。
 *
 * <p>🔴 三条硬约束，改之前先读：
 * <ol>
 *   <li><b>纯函数</b> —— ⛔ 不调 LLM、⛔ 不上网、⛔ 不查库、⛔ 不碰 Redis。判据的入参只有
 *       调用方<b>已经在手</b>的会员/商品/请求数据。理由：它挂在秒杀热路径上，「拦截器自己先挂」
 *       比「拦不住」更糟。</li>
 *   <li><b>规则表是顺序敏感的</b>：先命中的 <b>block</b> 短路返回；没有 block 时取风险级最高的一条
 *       <b>observe</b>（只留痕、不改判）。</li>
 *   <li><b>位置钉死</b>在 {@code SeckillTradeService.grab} 的「所有入参门禁之后、Redis 配额 CAS
 *       之前」—— ⛔ 不拖到建单，那时 Lua 的 {@code GETDEL} 已把通行证吃掉了（批78 那条教训）。</li>
 * </ol>
 *
 * <p>做静态工具而不是 {@code @Component}：它的判据是「给定上下文 ⇒ 给定裁决」，不需要 Spring
 * 就能证。
 */
public final class RiskRuleEngine {

    public static final String ACTION_BLOCK = "block";
    public static final String ACTION_OBSERVE = "observe";

    /** 会员账号非正常态。语义与登录处那句 `!Integer.valueOf(1).equals(member.getStatus())` 同源。 */
    public static final String RULE_MEMBER_DISABLED = "MEMBER_DISABLED";

    /** 幂等键形态可疑（观察档，不改判）。客户端正常生成的键是 UUID/时间戳一类的 URL-safe 串。 */
    public static final String RULE_IDEMPOTENCY_KEY_SHAPE = "IDEMPOTENCY_KEY_SHAPE";

    /** 幂等键的合法字符集（与 {@code grab} 的长度门是两件事：长度门在调用方，这里只管形态）。 */
    private static final Pattern IDEMPOTENCY_SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private RiskRuleEngine() {
    }

    /**
     * 跑一遍规则表。
     *
     * @return 永不返回 null；{@link Verdict#hit()} 为假表示一条规则都没命中
     */
    public static Verdict evaluate(Context ctx) {
        if (ctx == null) {
            return Verdict.pass();
        }

        // ---- 规则表（顺序即优先级）----

        // R1 · 会员非正常态 ⇒ 拦。可达性说明：token 不会因为账号被禁用而失效，
        //      「登录时禁用 ⇒ 拿不到票」挡住了新会话，但**禁用之前发的票**照样能走到这儿。
        UmsMember member = ctx.getMember();
        if (member != null && !Integer.valueOf(1).equals(member.getStatus())) {
            return new Verdict(RULE_MEMBER_DISABLED, 2, ACTION_BLOCK,
                    "会员状态非正常（status=" + member.getStatus() + "）");
        }

        // R2 · 幂等键形态可疑 ⇒ 只观察。⛔ 不改判：形态可疑不等于作弊，拦了会误伤正常客户端。
        String key = ctx.getIdempotencyKey();
        if (key != null && !key.isEmpty() && !IDEMPOTENCY_SAFE.matcher(key).matches()) {
            return new Verdict(RULE_IDEMPOTENCY_KEY_SHAPE, 0, ACTION_OBSERVE,
                    "幂等键含非常规字符");
        }

        return Verdict.pass();
    }

    /**
     * 规则引擎的输入 —— 只有调用方已经在手、且当前规则<b>真的用得到</b>的东西。
     * 加规则时再往里加字段，⛔ 不预先摆没人读的槽位。
     */
    public static final class Context {

        private final UmsMember member;
        private final String idempotencyKey;

        public Context(UmsMember member, String idempotencyKey) {
            this.member = member;
            this.idempotencyKey = idempotencyKey;
        }

        public UmsMember getMember() {
            return member;
        }

        public String getIdempotencyKey() {
            return idempotencyKey;
        }
    }

    /** 裁决。 */
    public static final class Verdict {

        private final String ruleCode;
        private final int riskLevel;
        private final String action;
        private final String reason;

        private Verdict(String ruleCode, int riskLevel, String action, String reason) {
            this.ruleCode = ruleCode;
            this.riskLevel = riskLevel;
            this.action = action;
            this.reason = reason;
        }

        static Verdict pass() {
            return new Verdict(null, 0, null, null);
        }

        /** null = 没有规则命中。 */
        public String getRuleCode() {
            return ruleCode;
        }

        public int getRiskLevel() {
            return riskLevel;
        }

        /** {@link #ACTION_BLOCK} / {@link #ACTION_OBSERVE}；未命中时为 null。 */
        public String getAction() {
            return action;
        }

        public String getReason() {
            return reason;
        }

        public boolean hit() {
            return ruleCode != null;
        }

        public boolean blocked() {
            return ACTION_BLOCK.equals(action);
        }
    }
}
