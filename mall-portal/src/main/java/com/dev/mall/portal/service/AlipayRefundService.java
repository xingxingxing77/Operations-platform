package com.dev.mall.portal.service;

import com.dev.mall.portal.domain.RefundContext;

/**
 * 支付宝退款
 */
public interface AlipayRefundService {

    /**
     * 发起退款。先在本地落 refund_trade_no 再调通道，
     * 进程在「已发出请求、未收到响应」窗口崩溃时幂等键不会丢
     */
    RefundContext refund(Long applyId, String operatorMemberUsername);
}
