package com.dev.mall.portal.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI 短期票的签发与校验（批66-2，契约在 {@code plan/04} §6 冻结表）。
 *
 * <p><b>票只存内存</b>：这张表既是「签发即记账」也是「校验即读账」，重启即全清。
 * 刻意不落 Redis / 不落库 —— 会话态与 Sa-Token 同库会让一次误 FLUSHDB 双杀（{@code Plan-humun.md} §13 末），
 * 而 300 秒有效期的凭据本来就不该比进程活得久。
 *
 * <p><b>身份只从会话取</b>：{@code memberId} 由调用方（Controller）从 Sa-Token 会话里取出后传进来，
 * 请求体/请求参数里压根没有这个字段，所以「前端塞别人的 memberId 换到别人的票」这条路在形状上就不存在
 * （与 {@code MemberReadHistoryServiceImpl.java:63} 同一条纪律）。
 *
 * <p><b>批66 的校验强度</b>：随机不透明串 + 内存记账 + 回调校验（mall-ai 经
 * {@code POST /internal/ai/ticket/verify} 带 {@code X-Mall-Internal-Token} 来问）。
 * 自签短期 JWT（PyJWT 验签）在批70 落地，判据 70-1①「自签一张合法形状的票要真 401」就是它的变异证明。
 */
@Service
public class AiTicketService {

    /** 票的作用域：批66 只有对话这一档；M4 A2 起再加检索这一档（画像只读等要新增 scope 时在此登记）。 */
    public static final String SCOPE_CHAT = "chat";
    /**
     * 检索口（mall-search 的 {@code GET /aiSearch} → mall-ai 的 {@code POST /retrieval/search}）要的那一档。
     * 🔴 与 {@code chat} 分开是 mall-ai 侧的既定口径（{@code app/security/auth.py} 注释：单独一个 scope 而不是复用 chat）；
     * 换票口**一次发两条**：同一枚票既能对话也能检索，scope 的分离点仍在消费侧（mall-ai 逐个口判）。
     */
    public static final String SCOPE_SEARCH = "search";

    /** 一枚票同时带两档：数组是契约里冻结的形态（{@code AiTicketResult.scope: string[]}），加值是**追加**不是改写。 */
    private static final List<String> ISSUED_SCOPE = List.of(SCOPE_CHAT, SCOPE_SEARCH);

    /**
     * A6.2 营销那条的钥匙（批77-2）。🔴 与 {@code chat} **分开**是硬要求：
     * 会员拿着 chat 票就能让 AI 出券建议、再骗运营去点确认，那是把"能聊天"当成了"能发起营销动作"。
     */
    public static final String SCOPE_OPERATIONS = "ai:operations";

    /**
     * 运营票的两档：{@code chat} 让它能进 {@code /chat/stream}（与会员共用同一条流入口），
     * {@code ai:operations} 才是营销节点的门。⛔ **不给 {@code search}** —— 检索口是给会员逛商品用的。
     */
    private static final List<String> OPERATOR_SCOPE = List.of(SCOPE_CHAT, SCOPE_OPERATIONS);

    private static final Logger LOGGER = LoggerFactory.getLogger(AiTicketService.class);
    private static final int TICKET_BYTES = 16;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();

    @Value("${mall.ai.ticket-ttl-seconds:300}")
    private long ttlSeconds;

    private record Grant(Long memberId, String sessionId, List<String> scope, long expiresAtMillis) {
    }

    /** 换票：会员 id 只能来自登录态，sessionId 由服务端选定并记账（批344 起 = 登录会话指纹，见下）。 */
    public AiTicket issue(Long memberId, String loginToken) {
        long now = System.currentTimeMillis();
        sweepExpired(now);
        String ticket = newOpaqueValue();
        String sessionId = loginSessionScopedSessionId(memberId, loginToken);
        grants.put(ticket, new Grant(memberId, sessionId, ISSUED_SCOPE, now + ttlSeconds * 1000L));
        LOGGER.info("AI 换票 member_id={} session_id={} ttl={}s scope={} 在发票数={}", memberId, sessionId, ttlSeconds, ISSUED_SCOPE, grants.size());
        return new AiTicket(ticket, ttlSeconds, sessionId, ISSUED_SCOPE);
    }

    /**
     * 批344 · 台账 D 段 30 行（用户已拍）：sessionId **绑会员登录会话**。
     *
     * <p>改前每次换票都 `UUID.randomUUID()` ⇒ 票 5 分钟一换、mall-ai 拿到的 thread_id 跟着换：
     * 空闲超过票 TTL 再问一句，历史静默走丢（前端「剩 &lt;30 s 主动换票」把它变成必然）。
     * 现改成**登录态指纹**：同一次登录（同一枚 Sa-Token；`is-share:false` ⇒ 每次登录新 token）内
     * 反复换票**恒等**；重新登录/登出再登换新会话 —— 是"登录会话语义"，不是"一票一会话"。
     *
     * <p>形状仍是 UUID（`nameUUIDFromBytes` 确定性生成），下游「opaque + UUID 形状」的既有假设不动；
     * 指纹**不落 token 原文**（只当 hash 输入，输出反推不出登录凭据）。
     *
     * <p>🔴 接缝：本方法刻意做成纯静态 + 调用方传 token —— `StpMemberUtil.getTokenValue()` 是静态门，
     * 单测档没有 Sa-Token 上下文（与批339 `revokeAdminSession` 同一条纪律）。
     * 缺登录态 ⇒ fail-loud：⛔ 不许退回"每次随机"（那等于把本次修复静默作废）。
     */
    static String loginSessionScopedSessionId(Long memberId, String loginToken) {
        if (memberId == null || loginToken == null || loginToken.isBlank()) {
            throw new IllegalArgumentException("换票必须带会员登录态（memberId 与 token 都不可缺）");
        }
        return UUID.nameUUIDFromBytes(("mall-ai-session:" + memberId + ":" + loginToken)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * 运营换票（批77-2）。**只有运营能拿到 `ai:operations`**，而运营是 `ums_admin` —— 他的登录态在
     * mall-admin，不在会员体系里，所以这条路从 mall-admin 的换票口走进来（见 `plan/08` 批77 卡）。
     *
     * <p>🔴 票里**没有独立的运营字段**：`memberId` 用**保留负段** `-adminId`。会员 id 是自增主键、恒正，
     * 负段与会员不可能撞；而失败方向是安全的 —— 万一 mall-ai 哪处漏了会员域守卫，拿 `-3` 去查会员
     * 只会查到空，不会查到别人的数据（mall-ai 侧同名口径在 {@code app/security/auth.py}）。
     *
     * <p>⛔ 入参不许为负：{@code -(-3) = 3} 会把这张票变成**一张带 `ai:operations` 的会员票** ——
     * 那正是这条链最该防的越权形状，所以这里显式挡住，而不是"相信调用方"。
     */
    public AiTicket issueForOperator(long adminId) {
        return issueForOperator(adminId, null);
    }

    /**
     * 运营换票（可收窄 TTL）。{@code requestedTtlSeconds == null} ⇒ 沿用 {@code mall.ai.ticket-ttl-seconds}（300 s）；
     * 非空 ⇒ 必须落在 <b>1 ~ 配置值</b> 之间 —— 只许收窄，⛔ 借入参放宽（那会让一张运营票比既定安全档活得更久）。
     * 越界 fail-loud（调用方把它翻成结构化拒绝，⛔ 静默夹到上限）。
     */
    public AiTicket issueForOperator(long adminId, Integer requestedTtlSeconds) {
        if (adminId <= 0) {
            throw new IllegalArgumentException("adminId 必须为正：保留负段是运营票的标记，⛔ 不许由调用方指定");
        }
        long ttl = requestedTtlSeconds == null ? ttlSeconds : requestedTtlSeconds;
        if (ttl <= 0 || ttl > ttlSeconds) {
            throw new IllegalArgumentException("ttlSeconds 必须在 1~" + ttlSeconds + " 秒之间");
        }
        long now = System.currentTimeMillis();
        sweepExpired(now);
        String ticket = newOpaqueValue();
        String sessionId = UUID.randomUUID().toString();
        long subject = -adminId;
        grants.put(ticket, new Grant(subject, sessionId, OPERATOR_SCOPE, now + ttl * 1000L));
        LOGGER.info("AI 换票(运营) admin_id={} subject={} session_id={} ttl={}s scope={} 在发票数={}",
                adminId, subject, sessionId, ttl, OPERATOR_SCOPE, grants.size());
        return new AiTicket(ticket, ttl, sessionId, OPERATOR_SCOPE);
    }

    /** 校验：查不到 / 已过期都返回 {@code valid=false}，且区别 expired 这一位给前端分岔用。 */
    public AiTicketVerification verify(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return new AiTicketVerification(false, false, null, null, null, 0L);
        }
        Grant grant = grants.get(ticket);
        long now = System.currentTimeMillis();
        if (grant == null) {
            return new AiTicketVerification(false, false, null, null, null, 0L);
        }
        if (grant.expiresAtMillis() <= now) {
            grants.remove(ticket);
            return new AiTicketVerification(false, true, null, null, null, 0L);
        }
        return new AiTicketVerification(true, false, grant.memberId(), grant.sessionId(), grant.scope(),
                (grant.expiresAtMillis() - now) / 1000L);
    }

    /** 只用于判据：内存里现在挂着几张票。 */
    public int activeTicketCount() {
        return grants.size();
    }

    private String newOpaqueValue() {
        byte[] bytes = new byte[TICKET_BYTES];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** 过期票在每次签发时清一遍：300 秒 TTL + 单进程，量级不需要专门的定时器。 */
    private void sweepExpired(long now) {
        grants.entrySet().removeIf(e -> e.getValue().expiresAtMillis() <= now);
    }
}
