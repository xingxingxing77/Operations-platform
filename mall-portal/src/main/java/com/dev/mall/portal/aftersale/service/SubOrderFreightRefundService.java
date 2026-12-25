package com.dev.mall.portal.aftersale.service;

import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.portal.payment.dao.PortalPaymentDao;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 整子单全退时给最后一笔成功退款补记运费（B-MT9-2a）。
 *
 * <p>判定在退款执行时完成（不在创建售后时），本方法短事务包住「锁子单 → 复核其他非拒绝申请都已退款成功、
 * 本次凑齐全退、无其他带运费申请 → 条件更新本次 return_amount/freight_refund_amount」；
 * 提交后金额冻结，之后不再追改。被拒绝申请不计入全退判定，拒绝后仲裁通过时重新复核。
 */
@Service
public class SubOrderFreightRefundService {

    private static final int APPLY_REJECTED = 3;
    private static final int REFUND_SUCCESS = 1;

    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private PortalPaymentDao paymentDao;

    @Transactional
    public RefundContext applyFullRefundFreightIfNeeded(Long applyId) {
        RefundContext initial = paymentDao.selectRefundContext(applyId);
        if (initial == null || initial.getSubOrderId() == null) {
            return initial;
        }
        Long subOrderId = initial.getSubOrderId();
        subOrderMapper.lockSubOrder(subOrderId);
        RefundContext context = paymentDao.selectRefundContext(applyId);
        if (context == null) {
            return null;
        }
        if (context.getFreightRefundAmount() != null && context.getFreightRefundAmount().signum() > 0) {
            return context;
        }
        OmsSubOrder subOrder = subOrderMapper.selectByPrimaryKey(subOrderId);
        if (subOrder == null || subOrder.getFreightAmount() == null || subOrder.getFreightAmount().signum() <= 0) {
            return context;
        }
        List<OmsOrderReturnApply> applies = returnApplyMapper.selectBySubOrderId(subOrderId);
        if (applies == null) {
            applies = new ArrayList<>();
        }
        boolean otherCarriesFreight = false;
        boolean othersAllSuccess = true;
        for (OmsOrderReturnApply apply : applies) {
            if (Integer.valueOf(APPLY_REJECTED).equals(apply.getStatus())) {
                continue;
            }
            if (context.getApplyId().equals(apply.getId())) {
                continue;
            }
            if (apply.getFreightRefundAmount() != null && apply.getFreightRefundAmount().signum() > 0) {
                otherCarriesFreight = true;
            }
            if (!Integer.valueOf(REFUND_SUCCESS).equals(apply.getRefundStatus())) {
                othersAllSuccess = false;
            }
        }
        if (otherCarriesFreight || !othersAllSuccess) {
            return context;
        }
        List<OmsOrderItem> items = subOrderMapper.selectItemsBySubOrderId(subOrderId);
        if (items == null || items.isEmpty()) {
            return context;
        }
        for (OmsOrderItem item : items) {
            int returned = 0;
            for (OmsOrderReturnApply apply : applies) {
                if (Integer.valueOf(APPLY_REJECTED).equals(apply.getStatus())) {
                    continue;
                }
                if (item.getId().equals(apply.getOrderItemId())) {
                    returned += apply.getReturnQuantity() == null ? 0 : apply.getReturnQuantity();
                }
            }
            int purchased = item.getProductQuantity() == null ? 0 : item.getProductQuantity();
            if (purchased <= 0 || returned != purchased) {
                return context;
            }
        }
        int rows = returnApplyMapper.addFreightRefund(applyId, subOrder.getFreightAmount());
        if (rows > 0) {
            return paymentDao.selectRefundContext(applyId);
        }
        return context;
    }
}
