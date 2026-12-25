package com.dev.mall.portal.ai.dto;

/**
 * mall-ai 回调校验票的入参。票是随机不透明串，所以这里只需要它。
 * 空白票不走 {@code @Valid}：{@link AiTicketService#verify} 把它当「查不到」处理。
 */
public record AiTicketVerifyParam(String ticket) {
}
