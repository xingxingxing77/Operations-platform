package com.dev.mall.portal.aftersale.service;

import com.dev.mall.portal.member.service.UmsMemberService;

import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.mapper.OmsRefundSideEffectFailLogMapper;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderItemExample;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import com.dev.mall.model.OmsRefundSideEffectFailLog;
import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.payment.dao.PortalPaymentDao;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * B-MT5 退款成功后的优惠券/积分/成长值副作用：
 * 新子单路径按累计退款比例处理，失败不阻断退款、落 {@code oms_refund_side_effect_fail_log} 并可按条重试。
 *
 * <p>每个 apply 的增量按「同一订单成功退款中 id 小于/小于等于本 apply 的累计额」确定，
 * 这样重试一条旧 apply 时重新算出的 delta 与首次一致，且多笔按序退款的总量可加。
 */
@Service
public class RefundSideEffectService {

    public static final String EFFECT_COUPON_RETURN = "COUPON_RETURN";
    public static final String EFFECT_POINTS_RETURN = "POINTS_RETURN";
    public static final String EFFECT_INTEGRATION_REVERSAL = "INTEGRATION_REVERSAL";
    public static final String EFFECT_GROWTH_REVERSAL = "GROWTH_REVERSAL";

    private static final Logger LOGGER = LoggerFactory.getLogger(RefundSideEffectService.class);

    @Autowired
    private PortalCouponDao portalCouponDao;
    @Autowired
    private UmsMemberService umsMemberService;
    @Autowired
    private PortalPaymentDao paymentDao;
    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private OmsRefundSideEffectFailLogMapper failLogMapper;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;

    /** 退款成功（新子单路径）后执行四类副作用；单类失败只记失败账不抛出。 */
    public void applySuccessfulRefund(RefundContext context) {
        if (context == null || context.getApplyId() == null) {
            return;
        }
        List<OmsOrderReturnApply> successes = listSuccessfulByOrder(context.getOrderId());
        BigDecimal before = sumBefore(successes, context.getApplyId());
        BigDecimal current = refundNetOfFreight(context);
        BigDecimal after = before.add(current);

        if (isFullOrderRefunded(context.getOrderId())) {
            runEffect(context, EFFECT_COUPON_RETURN, () ->
                    portalCouponDao.returnUsedCouponByOrder(context.getOrderId()));
        }
        if (context.getMemberId() == null) {
            LOGGER.warn("退款成功但订单读不到会员（无法处理积分/成长值副作用）applyId:{} orderId:{}",
                    context.getApplyId(), context.getOrderId());
        } else {
            Long memberId = context.getMemberId();
            BigDecimal pay = nvl(context.getOrderPayAmount());
            int useReturn = target(context.getOrderUseIntegration(), after, pay)
                    - target(context.getOrderUseIntegration(), before, pay);
            if (useReturn > 0) {
                runEffect(context, EFFECT_POINTS_RETURN, () ->
                        umsMemberService.addIntegrationAndGrowth(memberId, useReturn, 0,
                                IntegrationChangeSource.REFUND_POINTS_RETURN,
                                "退款退回抵扣积分 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn()));
            }
            int integrationDelta = target(context.getOrderIntegration(), after, pay)
                    - target(context.getOrderIntegration(), before, pay);
            if (integrationDelta > 0) {
                runEffect(context, EFFECT_INTEGRATION_REVERSAL, () ->
                        umsMemberService.reverseIntegrationAndGrowth(memberId, integrationDelta, 0,
                                IntegrationChangeSource.REFUND_REVERSAL,
                                "退款冲销积分 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn()));
            }
            int growthDelta = target(context.getOrderGrowth(), after, pay)
                    - target(context.getOrderGrowth(), before, pay);
            if (growthDelta > 0) {
                runEffect(context, EFFECT_GROWTH_REVERSAL, () ->
                        umsMemberService.reverseIntegrationAndGrowth(memberId, 0, growthDelta,
                                IntegrationChangeSource.REFUND_REVERSAL,
                                "退款冲销成长值 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn()));
            }
        }
        refreshSubOrderRefundStatus(context.getSubOrderId());
    }

    /** 重试单条失败记录：成功把 status 置 1、写 replay_time；失败累加 attempts 仍为 0。 */
    public int retryFailLog(Long logId) {
        OmsRefundSideEffectFailLog log = failLogMapper.selectByPrimaryKey(logId);
        if (log == null || !Integer.valueOf(0).equals(log.getStatus())) {
            return 0;
        }
        // 先原子抢占（0→3），失败后释放回 0 并累加 attempts；并发重试只有一个能执行副作用。
        if (failLogMapper.claimRetry(logId) == 0) {
            return 0;
        }
        RefundContext context = paymentDao.selectRefundContext(log.getApplyId());
        if (context == null) {
            failLogMapper.releaseRetry(logId, "refund context missing");
            return 0;
        }
        try {
            applySingleEffect(log.getEffectType(), context);
            return failLogMapper.markResolved(logId);
        } catch (RuntimeException e) {
            String error = e.getClass().getName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            if (error.length() > 500) {
                error = error.substring(0, 500);
            }
            LOGGER.warn("退款副作用重试失败 id:{} applyId:{} type:{} error:{}",
                    logId, log.getApplyId(), log.getEffectType(), e.getClass().getName());
            failLogMapper.releaseRetry(logId, error);
            return 0;
        }
    }

    /** 扫描待重试记录并逐条重试，返回本次成功条数。 */
    public int retryPending(int limit) {
        List<OmsRefundSideEffectFailLog> pending = failLogMapper.selectPending(0, limit);
        if (pending == null || pending.isEmpty()) {
            return 0;
        }
        int ok = 0;
        for (OmsRefundSideEffectFailLog log : pending) {
            ok += retryFailLog(log.getId());
        }
        return ok;
    }

    /** 按状态查失败账（后台可见）；limit 走 SQL LIMIT。 */
    public List<OmsRefundSideEffectFailLog> listByStatus(Integer status, int limit) {
        return failLogMapper.selectPending(status == null ? 0 : status, limit);
    }

    private void applySingleEffect(String effectType, RefundContext context) {
        List<OmsOrderReturnApply> successes = listSuccessfulByOrder(context.getOrderId());
        BigDecimal before = sumBefore(successes, context.getApplyId());
        BigDecimal after = before.add(refundNetOfFreight(context));
        BigDecimal pay = nvl(context.getOrderPayAmount());
        switch (effectType) {
            case EFFECT_COUPON_RETURN:
                if (isFullOrderRefunded(context.getOrderId())) {
                    portalCouponDao.returnUsedCouponByOrder(context.getOrderId());
                }
                return;
            case EFFECT_POINTS_RETURN: {
                requireMember(context);
                int delta = target(context.getOrderUseIntegration(), after, pay)
                        - target(context.getOrderUseIntegration(), before, pay);
                if (delta > 0) {
                    umsMemberService.addIntegrationAndGrowth(context.getMemberId(), delta, 0,
                            IntegrationChangeSource.REFUND_POINTS_RETURN,
                            "退款退回抵扣积分 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn());
                }
                return;
            }
            case EFFECT_INTEGRATION_REVERSAL: {
                requireMember(context);
                int delta = target(context.getOrderIntegration(), after, pay)
                        - target(context.getOrderIntegration(), before, pay);
                if (delta > 0) {
                    umsMemberService.reverseIntegrationAndGrowth(context.getMemberId(), delta, 0,
                            IntegrationChangeSource.REFUND_REVERSAL,
                            "退款冲销积分 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn());
                }
                return;
            }
            case EFFECT_GROWTH_REVERSAL: {
                requireMember(context);
                int delta = target(context.getOrderGrowth(), after, pay)
                        - target(context.getOrderGrowth(), before, pay);
                if (delta > 0) {
                    umsMemberService.reverseIntegrationAndGrowth(context.getMemberId(), 0, delta,
                            IntegrationChangeSource.REFUND_REVERSAL,
                            "退款冲销成长值 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn());
                }
                return;
            }
            default:
                throw new IllegalStateException("未知退款副作用类型：" + effectType);
        }
    }

    private void requireMember(RefundContext context) {
        if (context.getMemberId() == null) {
            throw new IllegalStateException("订单缺少会员 id，无法重试积分/成长值副作用");
        }
    }

    private void runEffect(RefundContext context, String effectType, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            LOGGER.warn("退款副作用失败 applyId:{} orderId:{} type:{} error:{}",
                    context.getApplyId(), context.getOrderId(), effectType, e.getClass().getName());
            recordFailure(context, effectType, e);
        }
    }

    private void recordFailure(RefundContext context, String effectType, RuntimeException e) {
        String error = e.getClass().getName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        if (error.length() > 500) {
            error = error.substring(0, 500);
        }
        try {
            failLogMapper.recordFailure(context.getApplyId(), context.getOrderId(),
                    context.getSubOrderId(), effectType, error);
        } catch (RuntimeException logEx) {
            LOGGER.error("写退款副作用失败账失败 applyId:{} type:{} error:{}",
                    context.getApplyId(), effectType, logEx.getClass().getName());
        }
    }

    /** 父单下全部订单明细的购买数量都被成功退款覆盖时才认定「整单全退」。 */
    public boolean isFullOrderRefunded(Long orderId) {
        OmsOrderItemExample itemExample = new OmsOrderItemExample();
        itemExample.createCriteria().andOrderIdEqualTo(orderId);
        List<OmsOrderItem> items = orderItemMapper.selectByExample(itemExample);
        if (items == null || items.isEmpty()) {
            return false;
        }
        List<OmsOrderReturnApply> successes = listSuccessfulByOrder(orderId);
        for (OmsOrderItem item : items) {
            int returned = 0;
            for (OmsOrderReturnApply apply : successes) {
                if (item.getId().equals(apply.getOrderItemId())) {
                    returned += apply.getReturnQuantity() == null ? 0 : apply.getReturnQuantity();
                }
            }
            int purchased = item.getProductQuantity() == null ? 0 : item.getProductQuantity();
            if (returned < purchased) {
                return false;
            }
        }
        return true;
    }

    private List<OmsOrderReturnApply> listSuccessfulByOrder(Long orderId) {
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andOrderIdEqualTo(orderId);
        List<OmsOrderReturnApply> rows = returnApplyMapper.selectByExample(example);
        List<OmsOrderReturnApply> successes = new ArrayList<>();
        if (rows != null) {
            for (OmsOrderReturnApply row : rows) {
                if (Integer.valueOf(1).equals(row.getRefundStatus())) {
                    successes.add(row);
                }
            }
        }
        return successes;
    }

    private static BigDecimal sumBefore(List<OmsOrderReturnApply> successes, Long currentApplyId) {
        BigDecimal sum = BigDecimal.ZERO;
        for (OmsOrderReturnApply row : successes) {
            if (row.getId() == null || currentApplyId == null) {
                continue;
            }
            if (row.getId() < currentApplyId) {
                sum = sum.add(nvl(row.getReturnAmount()).subtract(nvl(row.getFreightRefundAmount())));
            }
        }
        return sum;
    }

    /** 积分/成长值比例基数不含运费（B-MT9-2a）：运费只是补给买家的履约成本，不属于商品成交额。 */
    private static BigDecimal refundNetOfFreight(RefundContext context) {
        return nvl(context.getReturnAmount()).subtract(nvl(context.getFreightRefundAmount()));
    }

    private static int target(Integer original, BigDecimal cumulative, BigDecimal pay) {
        int points = original == null ? 0 : original;
        if (points <= 0 || pay == null || pay.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }
        if (cumulative.compareTo(pay) >= 0) {
            return points;
        }
        return BigDecimal.valueOf(points).multiply(cumulative)
                .divide(pay, 0, RoundingMode.HALF_UP).intValueExact();
    }

    private void refreshSubOrderRefundStatus(Long subOrderId) {
        if (subOrderId != null) {
            subOrderMapper.refreshRefundStatus(subOrderId);
        }
    }

    private static BigDecimal nvl(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
