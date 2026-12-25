package com.dev.mall.portal.payment.service.impl;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.internal.util.AlipaySignature;
import com.alipay.api.request.AlipayTradePagePayRequest;
import com.alipay.api.request.AlipayTradeQueryRequest;
import com.alipay.api.request.AlipayTradeWapPayRequest;
import com.alipay.api.response.AlipayTradeQueryResponse;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.portal.shared.config.AlipayConfig;
import com.dev.mall.portal.shared.config.AlipayGuardProperties;
import com.dev.mall.portal.payment.dto.AliPayParam;
import com.dev.mall.portal.payment.service.AlipayCallbackVerifier;
import com.dev.mall.portal.payment.service.AlipayService;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 支付宝支付实现：电脑/手机网站支付下单、异步回调验签与入账、主动查单。
 *
 * <p>回调 {@link #notify} 只在 RSA 验签与业务校验全部通过后才置订单为已支付，
 * 其余情况一律返回 "failure"（支付宝会按其策略重试），绝不静默认账；
 * 幂等与库存扣减由订单服务内部保证，重复回调不会重复入账。
 *
 * @date 2023/9/8
 */
@Slf4j
@Service
public class AlipayServiceImpl implements AlipayService {
    @Autowired
    private AlipayConfig alipayConfig;
    @Autowired
    private AlipayClient alipayClient;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private OmsPortalOrderService portalOrderService;
    @Autowired
    private AlipayGuardProperties guardProperties;
    /**
     * 回调事件的记录口（到达 / 被拒两类）。这几处写入刻意不放进事务：
     * 它们记录的是"支付宝把通知送到了、我方是否认可"，与订单入账的原子性是两回事。
     */
    @Autowired
    private com.dev.mall.portal.ops.component.TradeEventRecorder tradeEventRecorder;
    /** 电脑网站支付下单：组装必传参数，生成支付宝收银台的提交表单 HTML。 */
    @Override
    public String pay(AliPayParam aliPayParam) {
        AlipayTradePagePayRequest request = new AlipayTradePagePayRequest();
        if(StrUtil.isNotEmpty(alipayConfig.getNotifyUrl())){
            //异步接收地址，公网可访问
            request.setNotifyUrl(alipayConfig.getNotifyUrl());
        }
        if(StrUtil.isNotEmpty(alipayConfig.getReturnUrl())){
            //同步跳转地址
            request.setReturnUrl(alipayConfig.getReturnUrl());
        }
        //******必传参数******
        JSONObject bizContent = new JSONObject();
        //商户订单号，商家自定义，保持唯一性
        bizContent.put("out_trade_no", aliPayParam.getOutTradeNo());
        //支付金额，最小值0.01元
        bizContent.put("total_amount", aliPayParam.getTotalAmount());
        //订单标题，不可使用特殊符号
        bizContent.put("subject", aliPayParam.getSubject());
        //电脑网站支付场景固定传值FAST_INSTANT_TRADE_PAY
        bizContent.put("product_code", "FAST_INSTANT_TRADE_PAY");
        request.setBizContent(bizContent.toString());
        String formHtml = null;
        try {
            formHtml = alipayClient.pageExecute(request).getBody();
        } catch (AlipayApiException e) {
            e.printStackTrace();
        }
        return formHtml;
    }

    /**
     * 处理支付宝异步回调：验签 → 业务校验 → 记录到达事件 → 置已支付。
     * 校验不通过一律返回 "failure"，由支付宝按其策略重试。
     */
    @Override
    public String notify(Map<String, String> params) {
        boolean signVerified = false;
        try {
            //调用SDK验证签名
            signVerified = AlipaySignature.rsaCheckV1(params, alipayConfig.getAlipayPublicKey(), alipayConfig.getCharset(), alipayConfig.getSignType());
        } catch (AlipayApiException e) {
            log.error("支付回调签名校验异常！", e);
        }
        if (!signVerified) {
            log.warn("支付回调签名校验失败！out_trade_no:{}", params.get("out_trade_no"));
            // 验签不过也要记录事件：不写这一行，"回调到达但被拒"这条诊断信息就永远是空白
            tradeEventRecorder.recordCallbackRejected(params.get("out_trade_no"), "sign",
                    "signature-verify-failed", params);
            return "failure";
        }
        String outTradeNo = params.get("out_trade_no");
        // 订单只查一次：findOrderByOrderSn 提成局部量传给 verify，是为了给到达事件带上 order_id，
        // 纯取数复用，verify 的校验逻辑不受影响。
        OmsOrder callbackOrder = findOrderByOrderSn(outTradeNo);
        AlipayCallbackVerifier.Verdict verdict = AlipayCallbackVerifier.verify(params, callbackOrder,
                alipayConfig.getAppId(), guardProperties.getSellerId(),
                guardProperties.isCheckAppId(), guardProperties.isCheckSellerId());
        if (verdict != AlipayCallbackVerifier.Verdict.PASS) {
            // 不返回 success，支付宝会按自己的策略重试；这里绝不能静默认账
            log.error("支付回调校验未通过，verdict:{} out_trade_no:{} total_amount:{}",
                    verdict, outTradeNo, params.get("total_amount"));
            tradeEventRecorder.recordCallbackRejected(outTradeNo, "verdict", verdict, params);
            return "failure";
        }
        log.info("支付回调校验通过，out_trade_no:{} trade_status:{}", outTradeNo, params.get("trade_status"));
        // 幂等与扣库存在 paySuccessByOrderSn/paySuccess 内部保证，重复回调不会再扣一次
        tradeEventRecorder.recordCallbackReceived(outTradeNo, callbackOrder == null ? null : callbackOrder.getId(), params);
        portalOrderService.paySuccessByOrderSn(outTradeNo, 1,
                com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_ALIPAY_NOTIFY);
        return "success";
    }

    /** 按订单号查未删除的本地订单，命中多条时取第一条；查不到返回 null。 */
    private OmsOrder findOrderByOrderSn(String orderSn) {
        if (StrUtil.isEmpty(orderSn)) {
            return null;
        }
        OmsOrderExample example = new OmsOrderExample();
        example.createCriteria().andOrderSnEqualTo(orderSn).andDeleteStatusEqualTo(0);
        List<OmsOrder> orderList = orderMapper.selectByExample(example);
        return orderList.isEmpty() ? null : orderList.get(0);
    }

    /** 主动向支付宝查单；查得 TRADE_SUCCESS 且金额与本地订单一致才置为已支付（来源标记 pay-query）。 */
    @Override
    public String query(String outTradeNo, String tradeNo) {
        AlipayTradeQueryRequest request = new AlipayTradeQueryRequest();
        //******必传参数******
        JSONObject bizContent = new JSONObject();
        //设置查询参数，out_trade_no和trade_no至少传一个
        if(StrUtil.isNotEmpty(outTradeNo)){
            bizContent.put("out_trade_no",outTradeNo);
        }
        if(StrUtil.isNotEmpty(tradeNo)){
            bizContent.put("trade_no",tradeNo);
        }
        //交易结算信息: trade_settle_info
        String[] queryOptions = {"trade_settle_info"};
        bizContent.put("query_options", queryOptions);
        request.setBizContent(bizContent.toString());
        AlipayTradeQueryResponse response = null;
        try {
            response = alipayClient.execute(request);
        } catch (AlipayApiException e) {
            log.error("查询支付宝账单异常！",e);
        }
        if (response == null) {
            log.error("查询支付宝账单无响应（调用异常），out_trade_no:{}", outTradeNo);
            return "QUERY_FAILED";
        }
        if (response.isSuccess()) {
            log.info("查询支付宝账单成功！");
            if ("TRADE_SUCCESS".equals(response.getTradeStatus())) {
                OmsOrder order = findOrderByOrderSn(outTradeNo);
                if (order == null) {
                    log.error("查单返回成功但本地无此订单，out_trade_no:{}", outTradeNo);
                } else if (response.getTotalAmount() == null
                        || new java.math.BigDecimal(response.getTotalAmount()).compareTo(order.getPayAmount()) != 0) {
                    log.error("查单金额与订单应付不一致，拒绝置为已支付 out_trade_no:{} 通道金额:{} 订单金额:{}",
                            outTradeNo, response.getTotalAmount(), order.getPayAmount());
                } else {
                    // 主动查单入账的来源标记是 pay-query，与异步通知的 alipay-notify 区分开，便于对账排查
                    portalOrderService.paySuccessByOrderSn(outTradeNo, 1,
                            com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_PAY_QUERY);
                }
            }
        } else {
            log.error("查询支付宝账单失败！code:{} msg:{}", response.getCode(), response.getMsg());
        }
        //交易状态：WAIT_BUYER_PAY（交易创建，等待买家付款）、TRADE_CLOSED（未付款交易超时关闭，或支付完成后全额退款）、TRADE_SUCCESS（交易支付成功）、TRADE_FINISHED（交易结束，不可退款）
        return response.getTradeStatus();
    }

    /** 手机网站（WAP）支付下单：与 {@link #pay} 同构，product_code 用 WAP 场景的值。 */
    @Override
    public String webPay(AliPayParam aliPayParam) {
        AlipayTradeWapPayRequest request = new AlipayTradeWapPayRequest ();
        if(StrUtil.isNotEmpty(alipayConfig.getNotifyUrl())){
            //异步接收地址，公网可访问
            request.setNotifyUrl(alipayConfig.getNotifyUrl());
        }
        if(StrUtil.isNotEmpty(alipayConfig.getReturnUrl())){
            //同步跳转地址
            request.setReturnUrl(alipayConfig.getReturnUrl());
        }
        //******必传参数******
        JSONObject bizContent = new JSONObject();
        //商户订单号，商家自定义，保持唯一性
        bizContent.put("out_trade_no", aliPayParam.getOutTradeNo());
        //支付金额，最小值0.01元
        bizContent.put("total_amount", aliPayParam.getTotalAmount());
        //订单标题，不可使用特殊符号
        bizContent.put("subject", aliPayParam.getSubject());
        //手机网站支付默认传值FAST_INSTANT_TRADE_PAY
        bizContent.put("product_code", "QUICK_WAP_WAY");
        request.setBizContent(bizContent.toString());
        String formHtml = null;
        try {
            formHtml = alipayClient.pageExecute(request).getBody();
        } catch (AlipayApiException e) {
            e.printStackTrace();
        }
        return formHtml;
    }
}
