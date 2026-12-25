package com.dev.mall.portal.ai.service;

import com.dev.mall.portal.ai.dto.AiTicket;
import com.dev.mall.portal.ai.dto.AiTicketVerification;

import com.dev.mall.portal.ai.service.AiTicketService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AI 会话标识 {@code sessionId} 必须绑定会员的登录会话，而不是每次换票随机生成。
 *
 * <p>修改前 {@code AiTicketService.issue} 每次都调用 {@code UUID.randomUUID()}：票默认 300 秒过期，
 * 过期后重新换票就换一个 sessionId，mall-ai 侧的 thread_id 跟着变 ⇒ 会员空闲超过票的有效期再问一句，
 * 对话历史就静默丢了。本类不启动容器，覆盖登录会话语义的四种情况：
 * 同一登录态换票 sessionId 不变 / 换新 token 得到新会话 / 换会员得到新会话 / 缺登录态直接抛异常。
 * 走真实 HTTP 链路的验证在 {@code AiTicketIT}。
 */
class AiTicketSessionBindingTest {

    private AiTicketService service;

    @BeforeEach
    void setUp() {
        service = new AiTicketService();
        ReflectionTestUtils.setField(service, "ttlSeconds", 300L);
    }

    @Test
    @DisplayName("核心：同一登录态连续换票 ⇒ sessionId 逐字恒等（票面本身仍每张都是新的）")
    void sameLoginSessionKeepsOneAiSession() {
        AiTicket first = service.issue(11L, "login-token-a");
        AiTicket second = service.issue(11L, "login-token-a");

        assertThat(second.sessionId()).as("🔴 换票不得再换 sessionId（改前每次随机 ⇒ 本格必红）")
                .isEqualTo(first.sessionId());
        assertThat(second.ticket()).as("票本身仍每张都新发").isNotEqualTo(first.ticket());
        assertThat(service.verify(second.ticket()).sessionId())
                .as("两张票在校验侧要解出同一个会话").isEqualTo(first.sessionId());
    }

    @Test
    @DisplayName("换登录态（新 token）⇒ 换新会话（重登即新 thread，这是登录会话语义的负半）")
    void anotherLoginSessionGetsAnotherAiSession() {
        AiTicket before = service.issue(11L, "login-token-a");
        AiTicket after = service.issue(11L, "login-token-b");

        assertThat(after.sessionId()).as("token 换了而 sessionId 不换 = 绑到了账号而不是登录态")
                .isNotEqualTo(before.sessionId());
    }

    @Test
    @DisplayName("换会员（同 token 串）⇒ 换新会话（指纹里必须含身份，不许只按 token 分桶）")
    void anotherMemberGetsAnotherAiSession() {
        AiTicket a = service.issue(11L, "login-token-a");
        AiTicket b = service.issue(12L, "login-token-a");

        assertThat(b.sessionId()).isNotEqualTo(a.sessionId());
    }

    @Test
    @DisplayName("缺登录态 ⇒ fail-loud，且一张票都不许留下（⛔ 不许退回「每次随机」静默作废修复）")
    void missingLoginStateFailsLoud() {
        assertThatThrownBy(() -> service.issue(11L, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.issue(11L, "   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.issue(null, "login-token-a")).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.activeTicketCount()).as("被拒时不留半张票").isZero();
    }

    @Test
    @DisplayName("阳性对照：契约面UUID 形状 / 300 秒 / 校验认票逐字不动；scope=[search]（chat 档随对话链剔除收窄）")
    void contractShapeIsUnchanged() {
        AiTicket ticket = service.issue(11L, "login-token-a");

        assertThat(ticket.sessionId())
                .matches("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
                .as("指纹仍是 UUID 形状（下游「opaque + UUID」的假设不动）");
        assertThat(ticket.expiresIn()).isEqualTo(300L);
        assertThat(ticket.scope()).isEqualTo(List.of("search"));
        AiTicketVerification v = service.verify(ticket.ticket());
        assertThat(v.valid()).isTrue();
        assertThat(v.memberId()).isEqualTo(11L);
    }
}
