package com.dev.mall.portal.payment.channel;

import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeQueryRequest;
import com.alipay.api.response.AlipayTradeQueryResponse;
import com.dev.mall.portal.shared.config.AlipayConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * 支付宝真实查单通道（{@link PayQueryChannel} 的真实现，P4-3）。
 *
 * <p>与 {@code AlipayServiceImpl.query} 的两处刻意区别：一是不带「查单成功即落地支付」副作用
 * ——本通道服务 MallOps 对账口，查单不能顺手把要观察的异常修掉；二是成功响应顺带落一行录制
 * （{@link PayQueryRecorder}，录制失败只告警不影响查单），供 {@code replay} 通道离线回放。
 *
 * <p><b>档位 = 未验</b>：本环境刻意不配支付宝三项凭据（网关/appId/密钥对），代码面完整但
 * 真实通道从未跑通；只有人工在真通道上验证后才能把档位翻「已验」，不做运行时自动判定。
 *
 * <p>只在 {@code mall.ops.pay-query.channel=alipay} 时注册；配置缺省 = 无通道，查单口失败关闭。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.pay-query.channel", havingValue = "alipay")
public class AlipayPayQueryChannel implements PayQueryChannel {

    private static final Logger LOGGER = LoggerFactory.getLogger(AlipayPayQueryChannel.class);

    @Autowired
    private AlipayClient alipayClient;

    @Autowired
    private AlipayConfig alipayConfig;

    @Autowired
    private PayQueryRecorder recorder;

    @Override
    public String name() {
        return "alipay";
    }

    @Override
    public String tier() {
        return "未验";
    }

    /** 凭据缺一即环境不可用：先报环境问题，别让「没配密钥」伪装成业务失败（照 RefundChannel 口径）。 */
    @Override
    public void ensureUsable() {
        if (isBlank(alipayConfig.getGatewayUrl()) || isBlank(alipayConfig.getAppId())
                || isBlank(alipayConfig.getAppPrivateKey()) || isBlank(alipayConfig.getAlipayPublicKey())) {
            throw new IllegalStateException("支付宝查单通道凭据未配置（gatewayUrl/appId/appPrivateKey/alipayPublicKey），"
                    + "通道档位=未验；本环境刻意不配真凭据，请改用 local 桩或 replay 回放");
        }
    }

    /** 向支付宝查单并映射为事实；SDK 异常/响应不成功一律回 null（失败关闭，不猜测）。 */
    @Override
    public Fact query(long orderId, String orderSn, BigDecimal localPayAmount, Integer orderStatus) {
        AlipayTradeQueryRequest request = new AlipayTradeQueryRequest();
        JSONObject bizContent = new JSONObject();
        bizContent.put("out_trade_no", orderSn);
        bizContent.put("query_options", new String[] {"trade_settle_info"});
        request.setBizContent(bizContent.toJSONString());
        AlipayTradeQueryResponse response;
        try {
            response = alipayClient.execute(request);
        } catch (AlipayApiException ex) {
            LOGGER.warn("支付宝查单 SDK 异常（失败关闭）orderSn={} err={}", orderSn, ex.getMessage());
            return null;
        }
        if (response == null || !response.isSuccess()) {
            LOGGER.warn("支付宝查单无有效响应（失败关闭）orderSn={} code={} msg={}",
                    orderSn, response == null ? "-" : response.getCode(), response == null ? "-" : response.getMsg());
            return null;
        }
        // 录制是旁路：失败只留日志，不影响查单事实本身
        recorder.record(orderSn, response.getTradeStatus(), response.getTotalAmount(),
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        BigDecimal amount = response.getTotalAmount() == null ? null : new BigDecimal(response.getTotalAmount());
        return new Fact(response.getTradeStatus(), amount);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
