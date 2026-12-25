package com.dev.mall.portal.aftersale.channel;

import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.shared.config.AlipayConfig;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 真支付宝退款通道（默认实现）。行为与抽取接口之前的 {@code AlipayRefundServiceImpl.invokeAlipay} 保持一致：
 * 请求体只带三个字段（{@code out_trade_no}/{@code out_request_no}/{@code refund_amount}）、
 * 成功判定只有 {@code response.isSuccess()} 一条、异常一律向上抛，由调用方按「失败」落库，且不更换幂等号。
 *
 * <p>{@link #queryRefunded} 调用真实接口 {@code alipay.trade.fastpay.refund.query}
 * （接口名与响应字段名取自实际依赖的 alipay-sdk-java 4.40.630.ALL）。
 * 目前支付宝凭据未配置、{@code alipay.refund.enabled} 保持 {@code false}，真实链路尚未验证过，
 * 可达路径只有用 mock 客户端的单测 {@code AlipayRefundChannelQueryTest}。判定规则只认一个确定信号：
 * {@code refund_status} 逐值等于 {@code REFUND_SUCCESS} 才返回 {@code TRUE}；其余情况（接口失败、
 * 没有该字段、其他值、调用异常）一律返回 {@code null} 表示「结果未知」——接口应答 10000 只代表
 * 这次查询本身成功，不代表退款成功。
 *
 * <p>{@link #ensureUsable()} 除检查开关外还会逐项检查凭据：开关 {@code alipay.refund.enabled} 与
 * 凭据配置互相独立，若只查开关，「开关已置 true 但密钥还是占位值」的半配置状态会被误判为通道可用，
 * 直到 SDK 签名时才报错，而此时退款申请单已经占用了幂等号，报错读起来像代码坏了、诊断成本高。
 * 凭据检查放在占用幂等号之前执行，缺凭据时直接失败、不占号；这与同工程短信通道
 * {@code AliyunSmsChannel.ensureUsable}「凭据留空即拒」的行为保持一致。
 */
@Component
@ConditionalOnProperty(name = "mall.refund.channel", havingValue = "alipay", matchIfMissing = true)
public class AlipayRefundChannel implements RefundChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(AlipayRefundChannel.class);

    /**
     * 仓库配置文件中各凭据项的占位值（如 {@code appId: your appId}、{@code appPrivateKey: CHANGE_ME}）。
     * 只按整串相等判断，不做模糊匹配：真值里出现 "your appId" 这种子串的概率是零，
     * 而"忘换占位符"正是配置凭据时最容易踩的坑（改错了文件、只改了 dev 没改 prod 都会漏）。
     */
    static final Set<String> REPO_PLACEHOLDERS = Set.of("CHANGE_ME", "your appId", "your alipayPublicKey", "your appPrivateKey");

    /**
     * 退款查询响应里唯一的成功值。逐值精确比较，不做 {@code contains}、不忽略大小写。
     * 该值取自支付宝接口文档，真实链路尚未验证过。
     */
    private static final String REFUND_STATUS_SUCCESS = "REFUND_SUCCESS";

    @Autowired
    private AlipayClient alipayClient;
    /**
     * 注入的是 {@code AlipayClientConfig} 构建 {@code DefaultAlipayClient} 时用的同一个配置对象，
     * 不要另起一份 {@code @Value} 再抄一遍：两份数据可能出现不一致，守卫检查的值与客户端实际
     * 使用的值不再是同一份，守卫就形同虚设（且 kebab-case 与 camelCase 的属性名在
     * {@code @Value} 上未必互相解析）。
     */
    @Autowired
    private AlipayConfig alipayConfig;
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
        List<String> missing = unconfiguredCredentials();
        if (!missing.isEmpty()) {
            Asserts.fail("支付宝退款凭据未配置完整，缺：" + String.join("、", missing)
                    + "（真值只进 Nacos/环境变量，禁入库；四格都齐了才把 alipay.refund.enabled 置 true）");
        }
    }

    /**
     * 逐项回答「哪几项还没配」：null、全空白、或仍是仓库占位值，都算没配置。
     *
     * <p>返回的是配置键名（{@code alipay.appId} 这种配置中心里可见的写法），不是 Java 字段名，
     * 拿到报错信息即可直接定位要改的配置项，不用回来读源码。
     *
     * <p>包级可见是为了让单测（{@code AlipayRefundChannelCredentialTest}）能逐项断言被点名的配置键；
     * 若只留 {@code ensureUsable()} 一个入口，四项会合并成一条文案，分不清哪一项缺失。
     */
    List<String> unconfiguredCredentials() {
        List<String> missing = new ArrayList<>();
        check(missing, "alipay.gatewayUrl", alipayConfig.getGatewayUrl());
        check(missing, "alipay.appId", alipayConfig.getAppId());
        check(missing, "alipay.appPrivateKey", alipayConfig.getAppPrivateKey());
        check(missing, "alipay.alipayPublicKey", alipayConfig.getAlipayPublicKey());
        return missing;
    }

    private static void check(List<String> missing, String key, String value) {
        if (value == null || value.isBlank() || REPO_PLACEHOLDERS.contains(value.trim())) {
            missing.add(key);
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
        AlipayTradeFastpayRefundQueryRequest request = new AlipayTradeFastpayRefundQueryRequest();
        JSONObject bizContent = new JSONObject();
        // 两个单号必须与当初那次退款逐字相同：官方文档明说 out_request_no 换了照样返回成功、但查不到退款信息
        bizContent.put("out_trade_no", context.getOrderSn());
        bizContent.put("out_request_no", context.getRefundTradeNo());
        request.setBizContent(bizContent.toString());
        AlipayTradeFastpayRefundQueryResponse response;
        try {
            response = alipayClient.execute(request);
        } catch (Exception e) {
            // 查询本身失败只代表"问不出结果"，不能把异常往上抛：那会让整条退款请求在服务侧直接失败
            LOGGER.error("支付宝退款查单异常，按「说不清」处理 applyId:{} refundTradeNo:{} 异常类型:{}",
                    context.getApplyId(), context.getRefundTradeNo(), e.getClass().getName(), e);
            return null;
        }
        if (!response.isSuccess()) {
            LOGGER.warn("支付宝退款查单接口未成功，按「说不清」处理 applyId:{} refundTradeNo:{} code:{} subCode:{} subMsg:{}",
                    context.getApplyId(), context.getRefundTradeNo(), response.getCode(),
                    response.getSubCode(), response.getSubMsg());
            return null;
        }
        // 接口成功不等于退款成功：只有 refund_status 逐值等于 REFUND_SUCCESS 才返回 TRUE，其余一律 null
        boolean confirmed = REFUND_STATUS_SUCCESS.equals(response.getRefundStatus());
        LOGGER.warn("【通道未验】支付宝退款查单读数 applyId:{} refundTradeNo:{} refundStatus:{} 通道侧退款金额:{} 判定:{}",
                context.getApplyId(), context.getRefundTradeNo(), response.getRefundStatus(),
                response.getRefundAmount(), confirmed ? "已退成功" : "说不清");
        return confirmed ? Boolean.TRUE : null;
    }
}
