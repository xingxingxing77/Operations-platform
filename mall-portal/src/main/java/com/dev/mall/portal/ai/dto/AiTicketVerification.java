package com.dev.mall.portal.ai.dto;

import java.util.List;

/**
 * 票校验的结果。{@code valid=false} 时其余字段为 null，mall-ai 据此返回真实的 HTTP 401 + code:40101。
 *
 * @param expired 区分"票已过期"与"从未签发过这张票"两种失败原因，便于排查问题；
 *                对前端来说两者处理方式相同（都需要重新换票）
 */
public record AiTicketVerification(boolean valid, boolean expired, Long memberId, String sessionId,
                                   List<String> scope, long expiresIn) {
}
