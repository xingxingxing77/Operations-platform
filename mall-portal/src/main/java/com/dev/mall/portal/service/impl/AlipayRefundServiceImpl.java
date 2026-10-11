package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.AlipayRefundService;
import com.dev.mall.portal.service.refund.RefundChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 退款编排：状态门 + 幂等号 + 结果回写，**怎么把钱退出去**这件事整个交给 {@link RefundChannel}。
 *
 * <p>这层不变的规则（一条都不许挪进通道实现）：
 * 退款单号一旦落库就永不更换 —— 支付宝以 {@code out_request_no} 做幂等键，换号重发等于二次退款；
 * 🔴 先落库再调通道（{@link PortalPaymentDao#bindRefundTrade} 的条件更新），进程崩在中间也不会丢幂等键；
 * T-47：抢到号（受影响行数 1）才允许走到通道，抢输的一方一次都不许调。
 *
 * <p>通道选择由 {@code mall.refund.channel} 决定（{@code alipay} 默认 / {@code local} 桩），
 * 原来那个「{@code alipay.refund.enabled=false} 就直接 fail」的总开关跟着搬进了 {@code AlipayRefundChannel}
 * ⇒ 本服务不再关心用的是哪条通道，只关心「它说可用吗」（{@link RefundChannel#ensureUsable()} 排在所有业务校验之前）。
 */
@Service
public class AlipayRefundServiceImpl implements AlipayRefundService {
    private static final Logger LOGGER = LoggerFactory.getLogger(AlipayRefundServiceImpl.class);
    /**
     * 退货申请状态。权威口径是建表注释（{@code document/sql/mall.sql:760}）：
     * 0-&gt;待处理；1-&gt;退货中；2-&gt;已完成；3-&gt;已拒绝。
     *
     * <p>🔴 退款必须等到 <strong>2 已完成</strong>（后台确认收到退货，对应
     * {@code OmsOrderReturnApplyServiceImpl.updateStatus} 的 {@code status==2} 分支写 {@code receiveTime}）。
     * 这里原来写的是 1（= 退货中，货还没收到就能退钱），常量名 APPLY_FINISHED 与注释「1-&gt;已完成」也都标错，
     * 是一道资损门判错了状态值 —— 2026-09-22 做 Q9-c 真跑、拿 {@code status=1} 的申请当夹具时才暴露，登记为 T-45。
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
    /** 批176 · 退款成功时把该单用掉的券还回去（用户 10-05 裁决「退款要退券」；条件更新天然幂等）。 */
    @Autowired
    private com.dev.mall.portal.dao.PortalCouponDao portalCouponDao;
    /** D95 第二半 · 退款成功时把本单当初入账的积分/成长值冲销（允许负数；失败不阻断退款）。 */
    @Autowired
    private com.dev.mall.portal.service.UmsMemberService umsMemberService;

    /**
     * 规则 RF{orderReturnApplyId}-{序号}。当前实现只用 1 号，
     * 失败重发沿用同一个号，保证通道侧幂等键稳定。
     */
    public static String buildRefundTradeNo(Long applyId, int retry) {
        return "RF" + applyId + "-" + retry;
    }

    @Override
    public RefundContext refund(Long applyId, String operator) {
        // 顺序不能反：通道没开时先报「环境问题」，否则会把没配密钥说成业务没审批完
        refundChannel.ensureUsable();
        RefundContext context = paymentDao.selectRefundContext(applyId);
        if (context == null) {
            Asserts.fail("退货申请不存在");
        }
        // 2026-09-22 拍板 D-1：这里原本拿入参与 context.getMemberUsername() 比相等（「只能处理自己的退货申请」）。
        // 发起权移到后台后，操作人是管理员用户名，与申请单上的会员名不属于同一身份模型 —— 继续比要么恒定失败，
        // 要么退化成「调用方传谁就像谁」的假校验。身份与权限边界改由内部凭据 + 后台权限承担（D41/D42）。
        // 原第一道防线仍在（订单/申请单必须由 selectRefundContext 查得到、状态必须是已完成、金额不得超过实付）。
        if (context.getApplyStatus() == null || context.getApplyStatus() != APPLY_FINISHED) {
            Asserts.fail("退货申请尚未处理完成，不能退款");
        }
        if (context.getRefundStatus() != null && context.getRefundStatus() == REFUND_SUCCESS) {
            return context;
        }
        // T-48①：货得先在回程上。状态门（status==2）只说明"后台点过确认收货"，是人工动作；
        // 退货物流单号是系统里**唯一**能证明"这单真的寄回来了"的字段 ⇒ 没有它不许出钱。
        // 🔴 位置固定：排在"已退成功"短路之后（已退成功的申请被重复查询要照旧直接返回，不能被这道门打死）、
        //    排在 bindRefundTrade 之前（否则落了幂等号又被挡，下次重发会撞上条件更新 0 行，被读成"正在处理中"）。
        if (context.getCompanyNo() == null || context.getCompanyNo().isBlank()) {
            Asserts.fail("退货物流单号为空，不能退款");
        }
        BigDecimal amount = context.getReturnAmount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            Asserts.fail("退款金额非法");
        }
        if (context.getOrderPayAmount() != null && amount.compareTo(context.getOrderPayAmount()) > 0) {
            Asserts.fail("退款金额超过订单实付金额");
        }
        if (context.getRefundTradeNo() == null) {
            // 先落库再调通道：这一步崩溃不会丢幂等键，也就不会出现无法撤回的重复退款
            // 🔴 T-47：条件更新影响 0 行 = 幂等键刚被别的请求抢走，此时**绝不能**再调通道。
            // 原来这里不看返回值，于是并发下每个线程都往下走到 invokeAlipay，
            // "防重复退款"实际只剩支付宝按 out_request_no 去重兜底，我们自己的闸门等于没关。
            if (paymentDao.bindRefundTrade(applyId, buildRefundTradeNo(applyId, 1), amount) == 0) {
                context = paymentDao.selectRefundContext(applyId);
                if (context.getRefundStatus() != null && context.getRefundStatus() == REFUND_SUCCESS) {
                    return context;
                }
                Asserts.fail("该退货申请的退款正在处理中，请勿重复提交");
            }
            context = paymentDao.selectRefundContext(applyId);
        } else if (context.getRefundStatus() != null && context.getRefundStatus() == REFUND_INITIATED) {
            // 查单兜底：号已经落库、状态却还停在「已发起」= 上一次崩在「请求已发出、响应未写回」那个窗口。
            // 先问通道一句再决定，别直接重发；通道说「说不清」(null) 时才落到下面的重发（同一枚幂等号）。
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
     * 批176 · **退款成功的唯一收口**：写成功态 + 把券还回去（用户 10-05 裁决）。
     *
     * <p>🔴 为什么要收成一个方法：退款有**两条**成功路径 —— 主链路（`invokeChannel`）与**查单兜底**（号已落库、状态停在「已发起」时先问通道）。
     * 只在其中一条退券 = 另一条永远不退（漏退），而漏退恰恰是运营看不见的那种错。
     *
     * <p>🔴 券的退还**失败不阻断退款**：钱已经出门，不能因为"券没退成"把这次退款判失败（AGENTS「副作用不许打断主流程」，与批166 盖章同族）。
     * 失败只落一条 warn —— ⚠️ 如实登记：这意味着可能出现"退款成功但券仍占用"，而**当前没有失败账能看见它**
     * （那类账还只是纸面：`docs/backend/comment-ai-fail-log-change-order.md`）⇒ 是否建账见 `docs/decisions.md` D82①。
     */
    private void markRefunded(RefundContext context) {
        // 🔴 D95：成功态改成**条件写**（CAS）—— 只有"把 refund_status 从非 1 改成 1"的那一次返回 1。
        //    改前是无条件写；而下面那笔积分/成长值冲销是**累加 delta**，重复一次就会多扣一次。
        int won = paymentDao.markRefundSuccessOnce(context.getApplyId());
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
     * D95 第二半（2026-10-11 代定待认可）：把本单当初入账的积分/成长值**同笔冲销**。
     *
     * <p>三条口径：① **允许冲成负数** —— 会员可能已把积分花掉，截零会让「赚分→花分→退款」变成净赚（套利）；
     * ② **按 `return_amount / order_pay_amount` 比例冲** —— 退款额是**按订单项**算出来的
     * （`OmsPortalOrderReturnApplyServiceImpl:87` 的 `refundAmountOf`），整单退时比例恰为 1（逐值等于订单原值），
     * 部分退时按比例；③ **失败不阻断退款** —— 钱已经出门，不能因为"积分没冲回来"把这笔退款判失败
     * （与券退还那条同口径，`AGENTS.md`「副作用不许打断主流程」）。
     *
     * <p>⚠️ 如实登记的残余：冲销失败只落一条 warn ⇒ 可能出现"钱退了而积分未冲销"，**当前没有失败账能看见它**
     * （与 D82① 那笔讨论同族）；无 DDL 下靠 `markRefundSuccessOnce` 这道 CAS 保证**最多冲一次**。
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
            umsMemberService.reverseIntegrationAndGrowth(context.getMemberId(), integration, growth);
            LOGGER.info("退款成功已冲销积分/成长值 applyId:{} orderId:{} memberId:{} integration:{} growth:{}",
                    context.getApplyId(), context.getOrderId(), context.getMemberId(), integration, growth);
        } catch (RuntimeException e) {
            LOGGER.warn("退款成功但积分/成长值未能冲销（需人工核对）applyId:{} orderId:{} 异常类型:{}",
                    context.getApplyId(), context.getOrderId(), e.getClass().getName());
        }
    }

    /**
     * 按退款额占实付额的比例折算要冲的积分数。**整单退 ⇒ 原值直返、⛔ 不走除法**（不引进舍入）；
     * 缺任一格（订单/金额读不到）⇒ **返回 0**（⛔ 不猜、也不退化成"按全额冲"）。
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
     * 走到通道 ⇒ 成功写 1、明确失败与结果未知都写 2。
     * ⚪ 实测占位密钥会抛被 RuntimeException 包装的 InvalidKeyException，
     * 所以这里 catch 的是 {@code RuntimeException} 而不是 SDK 异常类型（历史坑，注释留在原处）。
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
        }
        if (!refunded) {
            LOGGER.error("退款未成功，已标 2-失败待重发 applyId:{} refundTradeNo:{} 通道:{}",
                    context.getApplyId(), context.getRefundTradeNo(), refundChannel.name());
        }
    }
}
