package com.dev.mall.portal.ai.service;

import com.dev.mall.portal.ai.dto.AiTicket;
import com.dev.mall.portal.ai.dto.AiTicketVerification;

import com.dev.mall.portal.ai.service.AiTicketService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证运营票的签发行为：运营票同样只由 mall-portal 签发，但作用域与身份标记与会员票不同。
 *
 * <p>四条要点：
 * <ol>
 *   <li>scope 是 {@code [chat, ai:operations]}——{@code chat} 才能进对话入口、{@code ai:operations}
 *       才是营销动作的门，且<b>不含 {@code search}</b>（检索作用域是给会员逛商品用的）；</li>
 *   <li>{@code verify} 把身份返回为保留负段 {@code -adminId}，mall-ai 侧据此认出"这是运营票"；</li>
 *   <li>入参为负必须被拒——否则 {@code -(-3) = 3} 会签出一张带 ai:operations 作用域的会员票，
 *       这是这条链最需要防的越权形态；</li>
 *   <li>对照：会员票不受影响（身份仍是正号；scope 收窄为 {@code [search]}，chat 档随对话链剔除）。</li>
 * </ol>
 */
class AiTicketServiceOperatorTest {

    private AiTicketService service;

    @BeforeEach
    void setUp() {
        service = new AiTicketService();
        // ttlSeconds 由 @Value 注入；纯单测不走 Spring，需要手动塞入，否则 TTL 为 0，票签出来即过期
        ReflectionTestUtils.setField(service, "ttlSeconds", 300L);
    }

    @Test
    void operatorTicketCarriesOperationsScopeAndNeverSearch() {
        AiTicket ticket = service.issueForOperator(7L);

        assertEquals(List.of("chat", "ai:operations"), ticket.scope());
        assertFalse(ticket.scope().contains("search"), "检索口⛔ 不给运营票");
        assertEquals(300L, ticket.expiresIn());
    }

    @Test
    void verifyReturnsTheReservedNegativeSubject() {
        AiTicket ticket = service.issueForOperator(7L);

        AiTicketVerification v = service.verify(ticket.ticket());

        assertTrue(v.valid() && !v.expired());
        assertEquals(Long.valueOf(-7L), v.memberId(), "运营身份 = 保留负段");
        assertEquals(List.of("chat", "ai:operations"), v.scope());
    }

    @Test
    void operatorTtlCanBeNarrowedButNeverWidened() {
        // SSE 一次性票需要 60 秒的短票，因此有效期允许收窄；缺省仍是 300 秒
        AiTicket shortTicket = service.issueForOperator(7L, 60);

        assertEquals(60L, shortTicket.expiresIn());
        assertTrue(service.verify(shortTicket.ticket()).valid(), "收窄后的票必须仍然可用");

        int before = service.activeTicketCount();
        assertThrows(IllegalArgumentException.class, () -> service.issueForOperator(7L, 301),
                "⛔ 借入参把票签得比配置的 300 s 更久");
        assertThrows(IllegalArgumentException.class, () -> service.issueForOperator(7L, 0));
        assertThrows(IllegalArgumentException.class, () -> service.issueForOperator(7L, -1));
        assertEquals(before, service.activeTicketCount(), "越界拒绝时⛔ 留下半张票");
    }

    @Test
    void negativeAdminIdIsRejectedInsteadOfBecomingAMemberTicket() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.issueForOperator(-7L));

        assertTrue(e.getMessage().contains("adminId"));
        assertEquals(0, service.activeTicketCount(), "被拒时⛔ 一张票都不许留下");
    }

    @Test
    void memberTicketIsUnaffected() {
        // 会员票签发需要多传一个登录态入参（sessionId 绑定登录会话）；本测试的断言语义不变
        AiTicket member = service.issue(11L, "it-member-token-a");

        AiTicketVerification v = service.verify(member.ticket());

        assertEquals(List.of("search"), v.scope());
        assertEquals(Long.valueOf(11L), v.memberId());
    }
}
