package com.dev.mall.portal.payment.service.impl;

import com.dev.mall.portal.payment.service.impl.AlipayRefundServiceImpl;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 本地退款单号规则。它同时是支付宝侧的 out_request_no（幂等键），
 * 所以一旦落库就永不更换 —— 换号重发等于二次退款。
 */
class AlipayRefundServiceTest {

    @Test
    void tradeNoFollowsPlanRule() {
        assertEquals("RF12-1", AlipayRefundServiceImpl.buildRefundTradeNo(12L, 1));
        assertEquals("RF345678-1", AlipayRefundServiceImpl.buildRefundTradeNo(345678L, 1));
    }

    @Test
    void retryKeepsSameKeyForSameApply() {
        // 重发沿用同一申请同一序号，保证通道侧识别为同一笔退款请求
        assertEquals(AlipayRefundServiceImpl.buildRefundTradeNo(88L, 1),
                AlipayRefundServiceImpl.buildRefundTradeNo(88L, 1));
    }

    @Test
    void tradeNoIsDistinctPerApply() {
        assertNotEquals(AlipayRefundServiceImpl.buildRefundTradeNo(1L, 1),
                AlipayRefundServiceImpl.buildRefundTradeNo(2L, 1));
    }
}
