package com.dev.mall.portal.payment.service.impl;

import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.payment.dao.PortalPaymentDao;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
import com.dev.mall.portal.aftersale.channel.RefundChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.dev.mall.common.util.RefundQuotaGuard;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.portal.aftersale.service.RefundSideEffectService;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 退款编排：状态校验 + 幂等号 + 结果回写，怎么把钱退出去整体交给 {@link RefundChannel}。
 *
 * <p>这层不变的规则（不许挪进通道实现）：
 * 退款单号一旦落库就永不更换——支付宝以 {@code out_request_no} 做幂等键，换号重发等于二次退款；
 * 先落库再调通道（{@link PortalPaymentDao#bindRefundTrade} 的条件更新），进程崩在中间也不会丢幂等键；
 * 只有抢占到幂等号（条件更新影响行数为 1）的一方才允许调通道，另一方一次都不许调。
 *
 * <p>通道选择由配置键 {@code mall.refund.channel} 决定（{@code alipay} 默认 / {@code local} 本地桩）；
 * 通道可用性开关（如 {@code alipay.refund.enabled=false} 直接失败）在各通道实现里检查。
 * 本服务不关心用的是哪条通道，只关心「它说可用吗」（{@link RefundChannel#ensureUsable()} 排在所有业务校验之前）。
 */
@Service
public class AlipayRefundServiceImpl implements AlipayRefundService {
    private static final Logger LOGGER = LoggerFactory.getLogger(AlipayRefundServiceImpl.class);
    /**
     * 退货申请状态，取值以建表注释为准（{@code document/sql/mall.sql:760}）：
     * 0-&gt;待处理；1-&gt;退货中；2-&gt;已完成；3-&gt;已拒绝。
     *
     * <p>退款必须等到 2-已完成（后台确认收到退货，对应
     * {@code OmsOrderReturnApplyServiceImpl.updateStatus} 的 {@code status==2} 分支写入 {@code receiveTime}）。
     * 只到 1-退货中就放行等于货还没收到就退钱，属于资金损失风险。
     */
    private static final int APPLY_FINISHED = 2;
    /** 退款状态：0-已发起（由 SQL 直接写入）,1-退款成功,2-退款失败 */
    private static final int REFUND_INITIATED = 0;
    private static final int REFUND_SUCCESS = 1;
    private static final int REFUND_FAILED = 2;

    @Autowired
    private PortalPaymentDao paymentDao;
    @Autowired
    private RefundChannel refundChannel;
    /** 退款成功时把该单用掉的优惠券还回去；退还走条件更新，天然幂等。 */
    @Autowired
    private com.dev.mall.portal.marketing.dao.PortalCouponDao portalCouponDao;
    /** 退款成功时把本单当初入账的积分/成长值按比例冲销（允许冲成负数；失败不阻断退款）。 */
    @Autowired
    private com.dev.mall.portal.member.service.UmsMemberService umsMemberService;
    /** B-MT5 子单退款：累计额度校验与四类副作用（券/抵扣积分退回/赠送积分与成长值冲销 + 失败账）。 */
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private RefundSideEffectService refundSideEffectService;
    @Autowired
    private com.dev.mall.portal.aftersale.service.SubOrderFreightRefundService subOrderFreightRefundService;

    /**
     * 规则 RF{orderReturnApplyId}-{序号}。当前实现只用 1 号，
     * 失败重发沿用同一个号，保证通道侧幂等键稳定。
     */
    public static String buildRefundTradeNo(Long applyId, int retry) {
        return "RF" + applyId + "-" + retry;
    }

    /** 对指定退货申请执行退款；已退成功的申请直接返回，不重复退款。 */
    @Override
    public RefundContext refund(Long applyId, String operator) {
        // 顺序不能反：通道没开时先报「环境问题」，否则会把没配密钥说成业务没审批完
        refundChannel.ensureUsable();
        RefundContext context = paymentDao.selectRefundContext(applyId);
        if (context == null) {
            Asserts.fail("退货申请不存在");
        }
        // 不拿操作人与申请单上的会员名比相等（旧逻辑是「只能处理自己的退货申请」）。
        // 发起权在后台，操作人是管理员用户名，与申请单上的会员名不属于同一身份模型——继续比要么恒定失败，
        // 要么退化成「调用方传谁就像谁」的假校验。身份与权限边界由内部凭据与后台权限承担。
        // 原有校验仍在：订单/申请单必须由 selectRefundContext 查得到、状态必须是已完成、金额不得超过实付。
        if (context.getApplyStatus() == null || context.getApplyStatus() != APPLY_FINISHED) {
            Asserts.fail("退货申请尚未处理完成，不能退款");
        }
        if (context.getRefundStatus() != null && context.getRefundStatus() == REFUND_SUCCESS) {
            return context;
        }
        // 货得先在回程上：状态门（status==2）只说明"后台点过确认收货"，是人工动作；
        // 退货物流单号是系统里唯一能证明"这单真的寄回来了"的字段，没有它不许出钱。
        // 位置固定：排在"已退成功"短路之后（已退成功的申请被重复查询要照旧直接返回，不能被这道门挡住）、
        // 排在 bindRefundTrade 之前（否则落了幂等号又被挡，下次重发会撞上条件更新 0 行，被读成"正在处理中"）。
        // 例外只有平台仲裁通过（APPROVE）：商家是从"待处理"直接拒绝的，会员从未进入"退货中"档，
        // 系统里没有可填寄回单号的入口；平台裁决本身即为退款依据。
        boolean arbitratedApprove = "APPROVE".equals(context.getArbitrateResult());
        if (!arbitratedApprove && (context.getCompanyNo() == null || context.getCompanyNo().isBlank())) {
            Asserts.fail("退货物流单号为空，不能退款");
        }
        BigDecimal amount = context.getReturnAmount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            Asserts.fail("退款金额非法");
        }
        if (context.getOrderPayAmount() != null && amount.compareTo(context.getOrderPayAmount()) > 0) {
            Asserts.fail("退款金额超过订单实付金额");
        }
        if (context.getSubOrderId() != null) {
            context = subOrderFreightRefundService.applyFullRefundFreightIfNeeded(applyId);
            if (context == null) {
                Asserts.fail("退货申请不存在");
            }
            amount = context.getReturnAmount();
            if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
                Asserts.fail("退款金额非法");
            }
            if (context.getOrderPayAmount() != null && amount.compareTo(context.getOrderPayAmount()) > 0) {
                Asserts.fail("退款金额超过订单实付金额");
            }
            validateNewPathQuota(context, amount);
        }
        if (context.getRefundTradeNo() == null) {
            // 先落库再调通道：这一步崩溃不会丢幂等键，也就不会出现无法撤回的重复退款
            // 条件更新影响 0 行 = 幂等键刚被别的请求抢走，此时绝不能再调通道。
            // （不看返回值的话，并发下每个线程都会往下走，"防重复退款"就只剩支付宝按 out_request_no 去重兜底。）
            if (paymentDao.bindRefundTrade(applyId, buildRefundTradeNo(applyId, 1), amount) == 0) {
                context = paymentDao.selectRefundContext(applyId);
                if (context.getRefundStatus() != null && context.getRefundStatus() == REFUND_SUCCESS) {
                    return context;
                }
                Asserts.fail("该退货申请的退款正在处理中，请勿重复提交");
            }
            context = paymentDao.selectRefundContext(applyId);
        } else if (context.getRefundStatus() != null && context.getRefundStatus() == REFUND_INITIATED) {
            // 查单兜底：幂等号已经落库、状态却还停在「已发起」= 上一次崩在「请求已发出、响应未写回」的窗口。
            // 先问通道结果再决定，不要直接重发；通道说不清（null）时才走下面的重发（沿用同一幂等号）。
            Boolean refunded = refundChannel.queryRefunded(context);
            if (Boolean.TRUE.equals(refunded)) {
                markRefunded(context);
                LOGGER.warn("退款结果由查单兜底回填（未重发通道）applyId:{} refundTradeNo:{} channel:{}",
                        applyId, context.getRefundTradeNo(), refundChannel.name());
                return paymentDao.selectRefundContext(applyId);
            }
            LOGGER.info("退款查单未确认，按原幂等号重发 applyId:{} refundTradeNo:{} 通道回答:{} channel:{}",
                    applyId, context.getRefundTradeNo(), refunded, refundChannel.name());
        }
        invokeChannel(context);
        return paymentDao.selectRefundContext(applyId);
    }

    /**
     * 退款成功的统一出口：写成功态 + 把优惠券还回去。
     *
     * <p>收成一个方法是因为退款有两条成功路径——主链路（{@code invokeChannel}）与查单兜底
     * （幂等号已落库、状态停在「已发起」时先问通道）。只在其中一条退券，另一条就会漏退，
     * 而漏退恰恰是运营看不见的那种错。
     *
     * <p>券的退还失败不阻断退款：钱已经出门，不能因为"券没退成"把这次退款判失败。失败只落一条 warn 日志，
     * 这意味着可能出现"退款成功但券仍占用"的情况，目前没有专门的失败记录能让它显形，只能靠日志人工核对。
     */
    private void markRefunded(RefundContext context) {
        // 成功态用条件写（CAS）：只有"把 refund_status 从非 1 改成 1"的那一次返回 1。
        // 无条件写的话，下面的积分/成长值冲销是累加 delta，重复执行一次就会多扣一次。
        int won = paymentDao.markRefundSuccessOnce(context.getApplyId());
        if (context.getSubOrderId() != null) {
            // 新子单路径：按累计退款比例处理券/积分/成长值，失败落失败账可重试（不阻断退款）。
            if (won > 0) {
                try {
                    refundSideEffectService.applySuccessfulRefund(context);
                } catch (RuntimeException e) {
                    LOGGER.warn("退款成功但副作用处理异常（失败账可查/待重试）applyId:{} orderId:{} 异常类型:{}",
                            context.getApplyId(), context.getOrderId(), e.getClass().getName());
                    try {
                        subOrderMapper.refreshRefundStatus(context.getSubOrderId());
                    } catch (RuntimeException ignore) {
                        // 投影刷新失败不改变钱已退成功的事实
                    }
                }
            }
            return;
        }
        // legacy 存量订单：保留旧路径（退券 + 按本笔比例冲销赠送积分/成长值）。
        try {
            int rows = portalCouponDao.returnUsedCouponByOrder(context.getOrderId());
            if (rows > 0) {
                LOGGER.info("退款成功已退还优惠券 applyId:{} orderId:{} rows:{}",
                        context.getApplyId(), context.getOrderId(), rows);
            }
        } catch (RuntimeException e) {
            LOGGER.warn("退款成功但券未能退还（需人工核对）applyId:{} orderId:{} 异常类型:{}",
                    context.getApplyId(), context.getOrderId(), e.getClass().getName());
        }
        if (won > 0) {
            reverseIntegrationAndGrowth(context);
        }
    }

    /**
     * B-MT5 新子单路径的退款执行前额度复核：单项与子单分别按
     * 「其他处理中/已成功（排除已拒绝）+ 本笔」判定，防止并发审核绕过创建时的校验。
     */
    private void validateNewPathQuota(RefundContext context, BigDecimal amount) {
        if (context.getOrderItemId() == null || context.getSubOrderId() == null) {
            Asserts.fail("子单退款缺少明细或子单信息");
        }
        OmsOrderItem item = orderItemMapper.selectByPrimaryKey(context.getOrderItemId());
        OmsSubOrder sub = subOrderMapper.selectByPrimaryKey(context.getSubOrderId());
        if (item == null || sub == null || !context.getSubOrderId().equals(item.getSubOrderId())) {
            Asserts.fail("子单退款明细或子单不存在");
        }
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andOrderIdEqualTo(context.getOrderId());
        List<OmsOrderReturnApply> all = returnApplyMapper.selectByExample(example);
        if (all == null) {
            all = new ArrayList<>();
        }
        BigDecimal usedItem = BigDecimal.ZERO;
        BigDecimal usedSub = BigDecimal.ZERO;
        int usedQty = 0;
        for (OmsOrderReturnApply apply : all) {
            if (context.getApplyId() != null && context.getApplyId().equals(apply.getId())) {
                continue;
            }
            if (Integer.valueOf(3).equals(apply.getStatus())) {
                continue;
            }
            boolean sameItem = item.getId().equals(apply.getOrderItemId());
            BigDecimal fullAmount = apply.getReturnAmount() == null ? BigDecimal.ZERO : apply.getReturnAmount();
            BigDecimal freightPart = apply.getFreightRefundAmount() == null ? BigDecimal.ZERO : apply.getFreightRefundAmount();
            if (sameItem) {
                usedItem = usedItem.add(fullAmount.subtract(freightPart));
                usedQty += apply.getReturnQuantity() == null ? 0 : apply.getReturnQuantity();
            }
            if (sub.getId().equals(apply.getSubOrderId())) {
                usedSub = usedSub.add(fullAmount);
            }
        }
        int currentQty = context.getReturnQuantity() == null ? 1 : context.getReturnQuantity();
        BigDecimal unit = item.getRealAmount() == null
                ? (item.getProductPrice() == null ? BigDecimal.ZERO : item.getProductPrice())
                : item.getRealAmount();
        BigDecimal itemCap = unit.multiply(BigDecimal.valueOf(
                item.getProductQuantity() == null ? 0 : item.getProductQuantity()));
        BigDecimal subCap = nvl(sub.getTotalAmount())
                .subtract(nvl(sub.getPromotionAmount()))
                .subtract(nvl(sub.getCouponAmount()))
                .subtract(nvl(sub.getIntegrationAmount()));
        if (subCap.signum() < 0) {
            subCap = BigDecimal.ZERO;
        }
        BigDecimal freight = nvl(context.getFreightRefundAmount());
        BigDecimal currentItemAmount = amount.subtract(freight);
        BigDecimal currentSubCap = subCap.add(freight);
        RefundQuotaGuard.assertQuantityWithin(
                item.getProductQuantity() == null ? 0 : item.getProductQuantity(),
                usedQty, currentQty);
        RefundQuotaGuard.assertWithin(itemCap, usedItem, currentSubCap, usedSub, currentItemAmount, amount);
    }

    private static BigDecimal nvl(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * 把本单当初入账的积分/成长值随退款同笔冲销。
     *
     * <p>三条规则：一是允许冲成负数——会员可能已把积分花掉，截零会让「赚分→花分→退款」变成净赚（套利）；
     * 二是按 {@code return_amount / order_pay_amount} 的比例冲——退款额是按订单项算出来的
     * （见 {@code OmsPortalOrderReturnApplyServiceImpl#refundAmountOf}），整单退时比例恰为 1（逐值等于订单原值），
     * 部分退时按比例；三是失败不阻断退款——钱已经出门，不能因为"积分没冲回来"把这笔退款判失败。
     *
     * <p>残余风险：冲销失败只落一条 warn 日志，可能出现"钱退了而积分未冲销"，目前没有失败记录能看见它；
     * 靠 {@code markRefundSuccessOnce} 的条件写保证最多冲销一次。
     */
    private void reverseIntegrationAndGrowth(RefundContext context) {
        if (context.getMemberId() == null) {
            LOGGER.warn("退款成功但订单读不到会员（无法冲销积分/成长值）applyId:{} orderId:{}",
                    context.getApplyId(), context.getOrderId());
            return;
        }
        try {
            int integration = proportionalPoints(context.getOrderIntegration(),
                    context.getReturnAmount(), context.getOrderPayAmount());
            int growth = proportionalPoints(context.getOrderGrowth(),
                    context.getReturnAmount(), context.getOrderPayAmount());
            umsMemberService.reverseIntegrationAndGrowth(context.getMemberId(), integration, growth,
                    IntegrationChangeSource.REFUND_REVERSAL,
                    "退款冲销 applyId=" + context.getApplyId() + " orderSn=" + context.getOrderSn());
            LOGGER.info("退款成功已冲销积分/成长值 applyId:{} orderId:{} memberId:{} integration:{} growth:{}",
                    context.getApplyId(), context.getOrderId(), context.getMemberId(), integration, growth);
        } catch (RuntimeException e) {
            LOGGER.warn("退款成功但积分/成长值未能冲销（需人工核对）applyId:{} orderId:{} 异常类型:{}",
                    context.getApplyId(), context.getOrderId(), e.getClass().getName());
        }
    }

    /**
     * 按退款额占实付额的比例折算要冲销的积分数。整单退时直接返回原值、不走除法（不引入舍入）；
     * 订单积分数或金额缺任一项时返回 0（不猜测，也不退化成"按全额冲销"）。
     */
    private static int proportionalPoints(Integer orderPoints, BigDecimal returnAmount, BigDecimal orderPayAmount) {
        int points = orderPoints == null ? 0 : orderPoints;
        if (points == 0 || returnAmount == null || orderPayAmount == null
                || orderPayAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }
        if (returnAmount.compareTo(orderPayAmount) >= 0) {
            return points;
        }
        return BigDecimal.valueOf(points).multiply(returnAmount)
                .divide(orderPayAmount, 0, java.math.RoundingMode.HALF_UP).intValueExact();
    }

    /**
     * 调用退款通道：成功写 1-退款成功；明确失败与结果未知都写 2-退款失败。
     * 占位密钥会抛出被 RuntimeException 包装的 InvalidKeyException，
     * 所以这里捕获的是 {@code RuntimeException} 而不是 SDK 的具体异常类型。
     */
    private void invokeChannel(RefundContext context) {
        boolean refunded;
        try {
            refunded = refundChannel.refund(context);
        } catch (RuntimeException e) {
            // 通道异常时结果未知：标记 2-失败交给运营重查重发。
            // 单号绝不更换，重发在支付宝侧仍是同一笔退款请求，不会二次退钱
            refunded = false;
            LOGGER.error("调用退款通道异常 applyId:{} refundTradeNo:{} 通道:{} 异常类型:{}",
                    context.getApplyId(), context.getRefundTradeNo(), refundChannel.name(), e.getClass().getName(), e);
        }
        if (refunded) {
            markRefunded(context);
        } else {
            paymentDao.updateRefundStatus(context.getApplyId(), REFUND_FAILED);
            if (context.getSubOrderId() != null) {
                try {
                    subOrderMapper.refreshRefundStatus(context.getSubOrderId());
                } catch (RuntimeException e) {
                    LOGGER.warn("退款失败后刷新子单投影失败 applyId:{} subOrderId:{}",
                            context.getApplyId(), context.getSubOrderId());
                }
            }
        }
        if (!refunded) {
            LOGGER.error("退款未成功，已标 2-失败待重发 applyId:{} refundTradeNo:{} 通道:{}",
                    context.getApplyId(), context.getRefundTradeNo(), refundChannel.name());
        }
    }
}
