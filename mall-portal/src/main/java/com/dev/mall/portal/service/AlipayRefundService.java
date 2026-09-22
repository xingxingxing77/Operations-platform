package com.dev.mall.portal.service;

import com.dev.mall.portal.domain.RefundContext;

/**
 * 支付宝退款
 */
public interface AlipayRefundService {

    /**
     * 发起退款。先在本地落 refund_trade_no 再调通道，
     * 进程在「已发出请求、未收到响应」窗口崩溃时幂等键不会丢
     *
     * @param operator 操作人，<strong>只用于审计留痕</strong>（后台发起时是管理员用户名）。
     *                 2026-09-22 拍板 D-1 之后这里不再做会员归属比对：出钱动作的身份与权限边界
     *                 改由「内部凭据 + 后台登录态」承担，见 {@code docs/decisions.md} D41/D42
     */
    RefundContext refund(Long applyId, String operator);
}
