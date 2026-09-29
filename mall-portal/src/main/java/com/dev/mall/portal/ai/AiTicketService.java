package com.dev.mall.portal.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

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

    private static final Logger LOGGER = LoggerFactory.getLogger(AiTicketService.class);
    private static final int TICKET_BYTES = 16;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();

    @Value("${mall.ai.ticket-ttl-seconds:300}")
    private long ttlSeconds;

    private record Grant(Long memberId, String sessionId, List<String> scope, long expiresAtMillis) {
    }

    /** 换票：会员 id 只能来自登录态，sessionId 在这里生成 ⇒ 「服务端权威」指的是它由服务端选定并记账。 */
    public AiTicket issue(Long memberId) {
        long now = System.currentTimeMillis();
        sweepExpired(now);
        String ticket = newOpaqueValue();
        String sessionId = UUID.randomUUID().toString();
        grants.put(ticket, new Grant(memberId, sessionId, ISSUED_SCOPE, now + ttlSeconds * 1000L));
        LOGGER.info("AI 换票 member_id={} session_id={} ttl={}s scope={} 在发票数={}", memberId, sessionId, ttlSeconds, ISSUED_SCOPE, grants.size());
        return new AiTicket(ticket, ttlSeconds, sessionId, ISSUED_SCOPE);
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
