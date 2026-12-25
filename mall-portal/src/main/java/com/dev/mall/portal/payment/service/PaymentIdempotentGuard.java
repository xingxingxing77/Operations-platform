package com.dev.mall.portal.payment.service;

import com.dev.mall.portal.payment.dao.PortalPaymentDao;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 支付幂等闸门。
 * 支付宝回调与主动查单都会走这里，谁把订单从待付款改成已支付谁才许继续扣库存；
 * 重复回调拿到 0 行，必须直接当「已处理」返回，绝不能二次扣减。
 */
@Component
public class PaymentIdempotentGuard {

    @Autowired
    private PortalPaymentDao paymentDao;

    public boolean markPaidByOrderSn(String orderSn, Integer payType) {
        return paymentDao.markPaidByOrderSn(orderSn, payType) > 0;
    }

    public boolean markPaidById(Long orderId, Integer payType) {
        return paymentDao.markPaidById(orderId, payType) > 0;
    }
}
