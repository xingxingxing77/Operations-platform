package com.dev.mall.portal.service.refund;

import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.domain.RefundContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 真支付宝退款通道（默认实现）。行为与抽出接缝之前的 {@code AlipayRefundServiceImpl.invokeAlipay} 逐字对齐：
 * 请求体三枚字段（{@code out_trade_no}/{@code out_request_no}/{@code refund_amount}）、
 * 成功判据只有 {@code response.isSuccess()} 一条、异常一律往上抛由调用方按「失败」落库且**不换幂等号**。
 *
 * <p>🔴 {@link #queryRefunded} 恒返回 {@code null}：支付宝侧的退款查询是另一个接口
 * （{@code alipay.trade.fastpay.refund.query}），本仓没有凭据、也就没有一手读数证明过它的返回形状
 * ⇒ 按接缝的约定「说不清」处理，服务侧会照原幂等号重发（通道自己按 {@code out_request_no} 去重，不会二次退钱）。
 * 接上真查询属**通道未验**清单里的一条，别把这句读成「已实现」。
 */
@Component
@ConditionalOnProperty(name = "mall.refund.channel", havingValue = "alipay", matchIfMissing = true)
public class AlipayRefundChannel implements RefundChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(AlipayRefundChannel.class);

    @Autowired
    private AlipayClient alipayClient;
    @Value("${alipay.refund.enabled:false}")
    private boolean refundEnabled;

    @Override
    public String name() {
        return "alipay";
    }

    @Override
    public void ensureUsable() {
        if (!refundEnabled) {
            Asserts.fail("退款通道未开启（alipay.refund.enabled=false），仅在配好支付宝密钥后开放");
        }
    }

    @Override
    public boolean refund(RefundContext context) {
        AlipayTradeRefundRequest request = new AlipayTradeRefundRequest();
        JSONObject bizContent = new JSONObject();
        bizContent.put("out_trade_no", context.getOrderSn());
        bizContent.put("out_request_no", context.getRefundTradeNo());
        bizContent.put("refund_amount", context.getRefundAmount().toPlainString());
        request.setBizContent(bizContent.toString());
        AlipayTradeRefundResponse response = null;
        try {
            response = alipayClient.execute(request);
        } catch (Exception e) {
            // 通道异常时结果未知：抛出去，由调用方标 2-失败。单号绝不在这层换掉
            LOGGER.error("调用支付宝退款异常 applyId:{} refundTradeNo:{} 异常类型:{}",
                    context.getApplyId(), context.getRefundTradeNo(), e.getClass().getName(), e);
            throw new IllegalStateException("支付宝退款调用失败:" + e.getClass().getName(), e);
        }
        if (response.isSuccess()) {
            LOGGER.info("支付宝退款成功 applyId:{} refundTradeNo:{} fundChange:{}",
                    context.getApplyId(), context.getRefundTradeNo(), response.getFundChange());
            return true;
        }
        LOGGER.error("支付宝退款失败 applyId:{} refundTradeNo:{} code:{} msg:{}",
                context.getApplyId(), context.getRefundTradeNo(), response.getCode(), response.getMsg());
        return false;
    }

    @Override
    public Boolean queryRefunded(RefundContext context) {
        LOGGER.warn("支付宝退款查单未实现，按「说不清」处理 applyId:{} refundTradeNo:{}",
                context.getApplyId(), context.getRefundTradeNo());
        return null;
    }
}
