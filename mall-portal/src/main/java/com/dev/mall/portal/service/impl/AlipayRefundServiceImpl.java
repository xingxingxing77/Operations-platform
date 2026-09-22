package com.dev.mall.portal.service.impl;

import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.AlipayRefundService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 支付宝退款实现。
 * 退款单号一旦落库就永不更换：支付宝以 out_request_no 做幂等键，
 * 换号重发等于二次退款；同一单号重发最多被通道当成同一笔请求，不会重复退钱。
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
    /** 退款状态：1-退款成功,2-退款失败；已发起(0)由 SQL 直接写入 */
    private static final int REFUND_SUCCESS = 1;
    private static final int REFUND_FAILED = 2;

    @Autowired
    private PortalPaymentDao paymentDao;
    @Autowired
    private AlipayClient alipayClient;
    @Value("${alipay.refund.enabled:false}")
    private boolean refundEnabled;

    /**
     * 规则 RF{orderReturnApplyId}-{序号}。当前实现只用 1 号，
     * 失败重发沿用同一个号，保证通道侧幂等键稳定。
     */
    public static String buildRefundTradeNo(Long applyId, int retry) {
        return "RF" + applyId + "-" + retry;
    }

    @Override
    public RefundContext refund(Long applyId, String operator) {
        if (!refundEnabled) {
            Asserts.fail("退款通道未开启（alipay.refund.enabled=false），仅在配好支付宝密钥后开放");
        }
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
        }
        invokeAlipay(context);
        return paymentDao.selectRefundContext(applyId);
    }

    private void invokeAlipay(RefundContext context) {
        AlipayTradeRefundRequest request = new AlipayTradeRefundRequest();
        JSONObject bizContent = new JSONObject();
        bizContent.put("out_trade_no", context.getOrderSn());
        bizContent.put("out_request_no", context.getRefundTradeNo());
        bizContent.put("refund_amount", context.getRefundAmount().toPlainString());
        request.setBizContent(bizContent.toString());
        try {
            AlipayTradeRefundResponse response = alipayClient.execute(request);
            if (response.isSuccess()) {
                paymentDao.updateRefundStatus(context.getApplyId(), REFUND_SUCCESS);
                LOGGER.info("支付宝退款成功 applyId:{} refundTradeNo:{} fundChange:{}",
                        context.getApplyId(), context.getRefundTradeNo(), response.getFundChange());
            } else {
                paymentDao.updateRefundStatus(context.getApplyId(), REFUND_FAILED);
                LOGGER.error("支付宝退款失败 applyId:{} refundTradeNo:{} code:{} msg:{}",
                        context.getApplyId(), context.getRefundTradeNo(), response.getCode(), response.getMsg());
            }
        } catch (Exception e) {
            // 通道异常时结果未知：标记 2-失败交给运营重查重发。
            // 单号绝不更换，重发在支付宝侧仍是同一笔退款请求，不会二次退钱。
            // 实测占位密钥会抛被 RuntimeException 包装的 InvalidKeyException，
            // 只捕获 AlipayApiException 会漏成原始 500 且退款态永久停在 0。
            paymentDao.updateRefundStatus(context.getApplyId(), REFUND_FAILED);
            LOGGER.error("调用支付宝退款异常 applyId:{} refundTradeNo:{} 异常类型:{}",
                    context.getApplyId(), context.getRefundTradeNo(), e.getClass().getName(), e);
        }
    }
}
