package com.dev.mall.portal.ai;

import java.util.List;

/**
 * 票校验的结果。{@code valid=false} 时其余字段为 null，mall-ai 侧据此回真 HTTP 401 + code:40101。
 *
 * @param expired 区分「票过期」与「压根没发过这张票」，两位分开是为了判据能指出哪一条断了；
 *                但对前端只有一种翻译（都要重换票），见 mall-ai 的 401 口径
 */
public record AiTicketVerification(boolean valid, boolean expired, Long memberId, String sessionId,
                                   List<String> scope, long expiresIn) {
}
