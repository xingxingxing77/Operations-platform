package com.dev.mall.portal.ai.service;

import com.dev.mall.portal.ai.dto.AiTicket;
import com.dev.mall.portal.ai.dto.AiTicketVerification;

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
 * AI 短期票的签发与校验。
 *
 * <p>票只保存在本进程内存中，默认有效期 300 秒，服务重启即全部失效。刻意不写入 Redis 或数据库：
 * 票与会话共用存储时，一次误清库会同时丢失两者；而有效期只有几分钟的凭据也不需要跨进程共享。
 *
 * <p>票绑定的会员身份只能由 Controller 从登录会话中取出后传入，请求参数里没有 memberId，
 * 因此无法通过前端传参换取他人的票。
 *
 * <p>票是随机不透明串。mall-ai 通过内部接口 {@code POST /internal/ai/ticket/verify}
 * 携带内部令牌校验票的有效性与作用域。
 */
@Service
public class AiTicketService {

    /**
     * 对话作用域。C 端对话链已剔除（2026-11-08）：会员票不再携带它，
     * 只有运营票仍带（MallOps 诊断票经 {@code issueForOperator} 签发，见 OPERATOR_SCOPE）。
     */
    public static final String SCOPE_CHAT = "chat";
    /**
     * 检索作用域，用于 mall-search 的 {@code GET /aiSearch} 转发到 mall-ai 的检索接口。
     * 与对话作用域分开定义，由 mall-ai 在消费侧逐个接口校验。
     */
    public static final String SCOPE_SEARCH = "search";

    /**
     * 会员票只携带检索作用域（AI 搜索取票用）。历史值是 {@code (chat, search)}，
     * chat 档随对话链剔除收窄；验票侧对多余 scope 的容忍度不变，收窄是签发面收紧、不是验票面放宽。
     */
    private static final List<String> ISSUED_SCOPE = List.of(SCOPE_SEARCH);

    /**
     * 运营动作作用域。必须与对话作用域分开：只有对话票的会员不能借 AI 发起营销动作。
     */
    public static final String SCOPE_OPERATIONS = "ai:operations";

    /**
     * 运营票携带对话与运营动作两个作用域，可进入对话接口，也可执行营销动作；不包含检索作用域。
     * 现阶段唯一消费方是 MallOps 诊断/工作流（{@code OpsDiagnosisController} → {@code PortalAiTicketClient}），
     * 运营对话 UI 已随对话链剔除，scope 形状保持不动以免牵动 MallOps 验票。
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

    /** 为会员签发一张短期票。memberId 必须来自登录态，sessionId 绑定本次登录会话。 */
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
     * 生成与登录会话绑定的 sessionId。
     *
     * <p>同一枚登录 token 反复换票得到相同的 sessionId，因此票过期后重新换票仍能延续对话历史；
     * 重新登录会得到新 token，也就得到新的 sessionId。指纹由 memberId 与 token 确定性生成，
     * 不保存 token 原文。缺少登录态时直接抛异常，不会退化成每次随机生成。
     *
     * <p>本方法保持静态并显式接收 token，便于在没有 Sa-Token 上下文的单元测试中直接调用。
     */
    static String loginSessionScopedSessionId(Long memberId, String loginToken) {
        if (memberId == null || loginToken == null || loginToken.isBlank()) {
            throw new IllegalArgumentException("换票必须带会员登录态（memberId 与 token 都不可缺）");
        }
        return UUID.nameUUIDFromBytes(("mall-ai-session:" + memberId + ":" + loginToken)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** 为运营人员签发短期票，使用配置的默认有效期。 */
    public AiTicket issueForOperator(long adminId) {
        return issueForOperator(adminId, null);
    }

    /**
     * 为运营人员签发短期票，并允许把有效期收窄。
     *
     * <p>requestedTtlSeconds 为 null 时使用配置值；否则必须落在 1 到配置值之间，
     * 只允许缩短，不允许借入参延长。越界时抛异常，不做静默截断。
     *
     * <p>票中没有单独的运营字段，运营身份用负的 memberId 表示（{@code -adminId}）。
     * 会员主键恒为正，两者不会混淆；即使下游误用会员查询，也只会查不到数据。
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

    /** 校验票。票不存在或已过期都返回 valid=false，expired 字段用于区分两种情况。 */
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

    /** 当前内存中未清理的票数，供监控和测试使用。 */
    public int activeTicketCount() {
        return grants.size();
    }

    private String newOpaqueValue() {
        byte[] bytes = new byte[TICKET_BYTES];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** 签发时顺带清理过期票。票的有效期短且只在单进程内保存，不需要单独的定时任务。 */
    private void sweepExpired(long now) {
        grants.entrySet().removeIf(e -> e.getValue().expiresAtMillis() <= now);
    }
}
