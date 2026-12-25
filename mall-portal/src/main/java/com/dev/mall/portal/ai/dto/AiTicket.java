package com.dev.mall.portal.ai.dto;

import java.util.List;

/**
 * 换票响应体（契约见 {@code 原 AI 能力设计 04} §6 冻结表第一行）。
 *
 * @param ticket    短期票，前端只放内存，不落 localStorage
 * @param expiresIn 有效期秒数，前端据此在过期前重换票（B-F1）
 * @param sessionId 服务端权威的会话 id：{@code thread_id = memberId:sessionId} 的另一半由这里给，不由前端选
 * @param scope     票的作用域。类型取 {@code List<String>} 而不是字符串，是因为消费方已经冻结成数组
 *                  （{@code mall-app-web/src/types/ai.d.ts} 的 {@code AiTicketResult.scope: string[]}），
 *                  契约改动要两端同批 ⇒ 这里对齐它，不逼前端改一份已实测的类型
 */
public record AiTicket(String ticket, long expiresIn, String sessionId, List<String> scope) {
}
