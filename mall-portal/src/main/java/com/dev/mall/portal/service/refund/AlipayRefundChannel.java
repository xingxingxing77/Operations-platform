package com.dev.mall.portal.service.refund;

import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.config.AlipayConfig;
import com.dev.mall.portal.domain.RefundContext;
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
 * 真支付宝退款通道（默认实现）。行为与抽出接缝之前的 {@code AlipayRefundServiceImpl.invokeAlipay} 逐字对齐：
 * 请求体三枚字段（{@code out_trade_no}/{@code out_request_no}/{@code refund_amount}）、
 * 成功判据只有 {@code response.isSuccess()} 一条、异常一律往上抛由调用方按「失败」落库且**不换幂等号**。
 *
 * <p>🔴 {@link #queryRefunded} 自 <b>MO-D104-3a</b> 起接的是真接口 {@code alipay.trade.fastpay.refund.query}
 * （接口名与响应字段名取自本仓实际依赖的那枚 jar：{@code alipay-sdk-java 4.40.630.ALL}，
 * 由 {@code javap} 现证，⛔ 不是照博客抄的）。但它今天<b>仍然一行一手读数都没有</b>：三样凭据按用户口径不配、
 * {@code alipay.refund.enabled} 保持 {@code false} ⇒ 可达路径只有单测 {@code AlipayRefundChannelQueryTest}（mock 出来的客户端），
 * 所以<b>通道未验</b>这顶帽子没摘。决策表只认一个确定信号：{@code refund_status=REFUND_SUCCESS} 才答 {@code TRUE}，
 * 其余（接口失败 / 没有该字段 / 别的值 / 调用异常）一律答「说不清」{@code null} ——
 * 接口回 10000 只代表"这次查询成功了"，不代表退款成功（取证与两处二手出处见 {@code docs/api/payment-refund.md} §4.6）。
 *
 * <p><b>批297（A5）为什么给 {@link #ensureUsable()} 补了第二格</b>：原来这一句只回答「开关开了吗」，
 * 而开关是 {@code alipay.refund.enabled}、凭据是那四格配置 —— 两者**互相独立**，于是
 * 「开关先置 true、密钥还没换掉」这种半配状态会被读成「通道可用」，接着
 * ① 在 {@code AlipayRefundServiceImpl:98} 把幂等号 {@code RF{applyId}-1} 占上、
 * ② 撞进 SDK 的签名异常（空/占位私钥在签那一步才炸）、
 * ③ 被 {@code invokeChannel} 按「失败」写成 {@code refund_status=2}。
 * 报错读起来像代码坏了，而那枚申请单已经被占了一个幂等号（重发靠同号，行为没错，但诊断成本高）。
 * 同族的 {@code AliyunSmsChannel.ensureUsable} 一直是「凭据留空即拒」的口径（{@code :99-102}），
 * 本类补齐的就是这一格 —— 🔴 它排在 {@code bindRefundTrade} **之前**，所以缺凭据的一方**不占幂等号**。
 *
 * <p>⛔ 这批没有配任何凭据：{@code alipay.refund.enabled} 按用户口径保持 {@code false}，
 * 所以这一格守卫今天的可达路径只有单测（真通道在 dev/IT 都被 {@code mall.refund.channel=local} 换掉了），
 * 读数一律「通道未验」。它的价值在**凭据到位那一刻**：配齐 ⇒ 放行，没配齐 ⇒ 说得出缺哪一格。
 */
@Component
@ConditionalOnProperty(name = "mall.refund.channel", havingValue = "alipay", matchIfMissing = true)
public class AlipayRefundChannel implements RefundChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(AlipayRefundChannel.class);

    /**
     * 仓库副本里那四格的**占位值**（现读 {@code config/portal/mall-portal-dev.yaml:33-35} 与
     * {@code mall-portal-prod.yaml:33-35}，两份同形：{@code appId: your appId}、{@code alipayPublicKey: your alipayPublicKey}、
     * {@code appPrivateKey: CHANGE_ME}（dev）/{@code your appPrivateKey}（prod））。
     * 🔴 只按**整串相等**判，不做模糊匹配：真值里出现 "your appId" 这种子串的概率是零，
     * 而"忘换占位符"恰恰是「给凭据即完工」那一步最容易撞的坑（改错了文件、只改了 dev 没改 prod）。
     */
    static final Set<String> REPO_PLACEHOLDERS = Set.of("CHANGE_ME", "your appId", "your alipayPublicKey", "your appPrivateKey");

    /**
     * 退款查询响应里唯一的成功值（逐值比，⛔ 不做 {@code contains} / 忽略大小写 —— 判据 ⑥ 钉的就是这条）。
     * 🔴 这一格是<b>文档口径</b>不是一手读数：本仓无凭据，没拿过一次真响应证实它。
     */
    private static final String REFUND_STATUS_SUCCESS = "REFUND_SUCCESS";

    @Autowired
    private AlipayClient alipayClient;
    /**
     * 🔴 读的是 {@code AlipayClientConfig:17} 建那枚 {@code DefaultAlipayClient} 时用的**同一个对象**，
     * ⛔ 不是再抄一份 {@code @Value}：抄第二份就会出现「守卫看的那格和客户端实际用的那格不是同一格」，
     * 那种守卫恒真、也就等于没装（kebab-case 与 camelCase 在 {@code @Value} 上还不一定互相解析）。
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
     * 逐格回答「哪几枚还没填」：null/全空白，或仍是仓库副本里那串占位值，都算没配。
     *
     * <p>返回的是**配置名**（{@code alipay.appId} 这种 Nacos 里看得见的写法），不是 Java 字段名 ⇒
     * 报错的人拿着这句话能直接去改配置，不用回来读源码。
     *
     * <p>包级可见是给判据用的（{@code AlipayRefundChannelCredentialTest}）：要能逐格断"这一格被点名了"，
     * 只留 {@code ensureUsable()} 一个口的话，四格会塌成一条文案、分不清哪一格没接线。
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
        // 🔴 两枚号必须与当初那次退款**逐字相同**：官方明写 out_request_no 换了照样回成功、但没有退款信息
        bizContent.put("out_trade_no", context.getOrderSn());
        bizContent.put("out_request_no", context.getRefundTradeNo());
        request.setBizContent(bizContent.toString());
        AlipayTradeFastpayRefundQueryResponse response;
        try {
            response = alipayClient.execute(request);
        } catch (Exception e) {
            // 查单本身没跑成 ⇒ 只是"问不出结果"，⛔ 不许把异常往上抛：那会把整条退款请求炸在服务侧那一跳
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
        // 🔴 接口成功 ≠ 退款成功：只有 refund_status 逐值等于 REFUND_SUCCESS 才答 TRUE，其余一律 null
        boolean confirmed = REFUND_STATUS_SUCCESS.equals(response.getRefundStatus());
        LOGGER.warn("【通道未验】支付宝退款查单读数 applyId:{} refundTradeNo:{} refundStatus:{} 通道侧退款金额:{} 判定:{}",
                context.getApplyId(), context.getRefundTradeNo(), response.getRefundStatus(),
                response.getRefundAmount(), confirmed ? "已退成功" : "说不清");
        return confirmed ? Boolean.TRUE : null;
    }
}
