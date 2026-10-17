package com.dev.mall.portal.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批77-2 · 运营票的**签发侧**判据（(a2)：运营票仍由 mall-portal 唯一签发）。
 *
 * <p>四条读数：
 * <ol>
 *   <li>scope 是 {@code [chat, ai:operations]} —— {@code chat} 才能进流入口、{@code ai:operations} 才是营销那道门，
 *       且 ⛔ <b>不给 {@code search}</b>（检索口是给会员逛商品用的）；</li>
 *   <li>{@code verify} 把身份回成**保留负段** {@code -adminId}（mall-ai 侧靠它就分出"这是运营票"）；</li>
 *   <li>⛔ 入参为负必须被拒 —— 否则 {@code -(-3) = 3} 会签出一张「**带 ai:operations 的会员票**」，那是这条链最该防的越权形状；</li>
 *   <li>阳性对照：会员票不受影响（scope 仍是 {@code [chat, search]}、身份仍是正号）。</li>
 * </ol>
 */
class AiTicketServiceOperatorTest {

    private AiTicketService service;

    @BeforeEach
    void setUp() {
        service = new AiTicketService();
        // `ttlSeconds` 是 @Value 注入的；纯单测不走 Spring，得自己放进去，否则 TTL=0 ⇒ 票签出来即过期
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
        // MO-D104-WO-2.5：04 §A3:66 的 SSE 一次性票要 60 s 短票；缺省仍是 300 s（上一格）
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
        // 批344：会员票签发多一个「登录态」入参（sessionId 绑登录会话）；本格的断言语义不变
        AiTicket member = service.issue(11L, "it-member-token-a");

        AiTicketVerification v = service.verify(member.ticket());

        assertEquals(List.of("chat", "search"), v.scope());
        assertEquals(Long.valueOf(11L), v.memberId());
    }
}
