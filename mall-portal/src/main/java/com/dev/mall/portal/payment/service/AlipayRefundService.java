package com.dev.mall.portal.payment.service;

import com.dev.mall.portal.aftersale.dto.RefundContext;

/**
 * 支付宝退款服务：将退款申请提交到支付宝退款通道。
 */
public interface AlipayRefundService {

    /**
     * 发起退款。先把退款流水号 refund_trade_no 写入本地，再调用支付宝通道：
     * 进程若在「已发出请求、未收到响应」的窗口内崩溃，幂等键也不会丢。
     *
     * @param operator 操作人，<strong>只用于审计留痕</strong>（后台发起时是管理员用户名）。
     *                 本方法不做会员归属比对：退款动作的身份与权限校验由内部接口凭据与后台登录态承担
     */
    RefundContext refund(Long applyId, String operator);
}
