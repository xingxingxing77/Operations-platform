package com.dev.mall.portal.service.impl;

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
import com.dev.mall.portal.config.AlipayConfig;
import com.dev.mall.portal.config.AlipayGuardProperties;
import com.dev.mall.portal.domain.AliPayParam;
import com.dev.mall.portal.service.AlipayCallbackVerifier;
import com.dev.mall.portal.service.AlipayService;
import com.dev.mall.portal.service.OmsPortalOrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * @description 支付宝支付Service实现类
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
     * MO-D104-7b：回调面的台账写口（到达 / 被拒两类）。⛔ 本类这几处写**不在事务里** ——
     * 它们证的是「通道把通知送到了、我方认不认」，与入账的原子性分两档（细化稿 §2 目标 1）。
     */
    @Autowired
    private com.dev.mall.portal.component.TradeEventRecorder tradeEventRecorder;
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
            // MO-D104-7b 判据 T5：验签不过也要落账 —— 不写这一行，诊断域的 H2「回调到达但被拒」永远只有 unknown
            tradeEventRecorder.recordCallbackRejected(params.get("out_trade_no"), "sign",
                    "signature-verify-failed", params);
            return "failure";
        }
        String outTradeNo = params.get("out_trade_no");
        // 🔴 订单只查一次：把原来塞在 verify(...) 里的 findOrderByOrderSn 提成局部量，
        //    是为了给到达事件带上 order_id —— 纯取数复用，verify 的入参与判定逐字不变。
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
                com.dev.mall.portal.component.TradeEventRecorder.SOURCE_ALIPAY_NOTIFY);
        return "success";
    }

    private OmsOrder findOrderByOrderSn(String orderSn) {
        if (StrUtil.isEmpty(orderSn)) {
            return null;
        }
        OmsOrderExample example = new OmsOrderExample();
        example.createCriteria().andOrderSnEqualTo(orderSn).andDeleteStatusEqualTo(0);
        List<OmsOrder> orderList = orderMapper.selectByExample(example);
        return orderList.isEmpty() ? null : orderList.get(0);
    }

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
                    // MO-D104-7b 判据 T4：主动查单这一路入账的来源是 pay-query，与通知的 alipay-notify 要在读数上分得开
                    portalOrderService.paySuccessByOrderSn(outTradeNo, 1,
                            com.dev.mall.portal.component.TradeEventRecorder.SOURCE_PAY_QUERY);
                }
            }
        } else {
            log.error("查询支付宝账单失败！code:{} msg:{}", response.getCode(), response.getMsg());
        }
        //交易状态：WAIT_BUYER_PAY（交易创建，等待买家付款）、TRADE_CLOSED（未付款交易超时关闭，或支付完成后全额退款）、TRADE_SUCCESS（交易支付成功）、TRADE_FINISHED（交易结束，不可退款）
        return response.getTradeStatus();
    }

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
