package com.dev.mall.portal.payment.channel;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 本地支付查单桩（local 演示/测试通道；{@link PayQueryChannel} 的桩实现，形态照 {@code LocalStubRefundChannel}）。
 *
 * <p>存在的理由：支付查单这条接缝在 P4-3 之前<b>没有通道抽象层</b>（{@code AlipayServiceImpl.query}
 * 直连 SDK，且带「查单成功即落地支付」的副作用——对账检测一查就把要观察的异常修掉）。
 * 本桩只服务 internal 查单口，主流程一行不动。
 *
 * <p><b>事实源 = {@code ops_fault_injection} 表的活动故障注入行</b>（{@code active=1}，
 * 按 {@code order_id} 取最新一条）——本地环境下「通道返回什么」由注入的场景标注决定：
 * <pre>
 *   A_CALLBACK_LOST_* / A_TX_ROLLBACK_* ⇒ TRADE_SUCCESS + 金额=本地 pay_amount（一致）
 *   PAY_AMOUNT_MISMATCH_SHORT_1CENT     ⇒ TRADE_SUCCESS + 金额 -0.01
 *   PAY_AMOUNT_MISMATCH_OVER_1YUAN      ⇒ TRADE_SUCCESS + 金额 +1.00
 *   PAY_AMOUNT_MISMATCH_ZERO            ⇒ TRADE_SUCCESS + 金额 0.00
 *   NORMAL_DELAY_*                      ⇒ WAIT_BUYER_PAY
 * </pre>
 * <b>无活动注入行且订单已关（status 4/5）</b>⇒ TRADE_CLOSED（唯一能确定回答的非注入事实）；
 * <b>其余一律失败关闭（回 {@code null}，调用方转 409 CHANNEL_UNAVAILABLE）</b>——
 * 不静默调真渠道、未标注的场景不猜、注入表读不到也不猜。
 *
 * <p>只在 {@code mall.ops.pay-query.channel=local} 时存在（配置缺省没有该键，即只有显式开启该属性的
 * 演示/集成测试环境才有它；生产换真通道实现时替换本 bean 即可，不靠改主流程）。
 * 通道名保持历史线值 {@code local_stub}——mall-ai 证据面按这个字符串透传，改名会换证据形状。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.pay-query.channel", havingValue = "local")
public class LocalStubPayQuery implements PayQueryChannel {

    @Autowired
    private DataSource dataSource;

    @Override
    public String name() {
        return "local_stub";
    }

    @Override
    public String tier() {
        return "桩";
    }

    /** 桩无环境依赖：bean 存在即可用（不可用态 = bean 缺席，那是配置层的事，落在调用方的 409）。 */
    @Override
    public void ensureUsable() {
    }

    /** 查一笔订单的通道侧事实；查不了就返回 {@code null}（失败关闭，不做猜测）。 */
    @Override
    public Fact query(long orderId, String orderSn, BigDecimal localPayAmount, Integer orderStatus) {
        String scenario = activeScenario(orderId);
        if (scenario == null) {
            if (orderStatus != null && (orderStatus == 4 || orderStatus == 5)) {
                return new Fact("TRADE_CLOSED", localPayAmount);
            }
            return null;
        }
        if (localPayAmount == null) {
            return null;
        }
        return switch (scenario) {
            case "A_CALLBACK_LOST_PLAIN", "A_CALLBACK_LOST_DUPLICATE", "A_CALLBACK_LOST_ORDER_CANCELLED",
                 "A_TX_ROLLBACK_STOCK_SHORT", "A_TX_ROLLBACK_INTEGRAL_FAIL" ->
                    new Fact("TRADE_SUCCESS", localPayAmount);
            case "PAY_AMOUNT_MISMATCH_SHORT_1CENT" ->
                    new Fact("TRADE_SUCCESS", localPayAmount.subtract(new BigDecimal("0.01")));
            case "PAY_AMOUNT_MISMATCH_OVER_1YUAN" ->
                    new Fact("TRADE_SUCCESS", localPayAmount.add(BigDecimal.ONE));
            case "PAY_AMOUNT_MISMATCH_ZERO" ->
                    new Fact("TRADE_SUCCESS", new BigDecimal("0.00"));
            case "NORMAL_DELAY_WAITING_BUYER", "NORMAL_DELAY_TRADE_CREATED" ->
                    new Fact("WAIT_BUYER_PAY", localPayAmount);
            default -> null;
        };
    }

    /** 取该订单当前活动的故障注入场景名；无活动行或注入表读不到时返回 null（与失败关闭策略一致）。 */
    private String activeScenario(long orderId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT scenario FROM ops_fault_injection"
                     + " WHERE order_id = ? AND active = 1 ORDER BY id DESC LIMIT 1")) {
            ps.setLong(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }
}
