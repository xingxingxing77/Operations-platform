package com.dev.mall.portal.service.pay;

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
 * 本地支付查单桩（卡 M3 · 04 §B1 的 local 通道；形制照 {@code LocalStubRefundChannel}）。
 *
 * <p>存在的理由：支付查单这条接缝在现仓**没有通道抽象层**（{@code AlipayServiceImpl.query:116-160}
 * 直连 SDK，且带「查单成功即落地支付」的副作用——检测器一查就把要看的异常修掉）。
 * 所以本桩只服务新增的 internal 查单口，⛔ 一行不动主流程。
 *
 * <p>🔴 **事实源 = {@code ops_fault_injection} 活动台账**（M2 的 10 场景标注，`active=1` 按
 * `order_id` 取最新一条）——「通道那一半」在本地是**夹具事实**，由标注承载：
 * <pre>
 *   A_CALLBACK_LOST_* / A_TX_ROLLBACK_* ⇒ TRADE_SUCCESS + 金额=本地 pay_amount（一致）
 *   PAY_AMOUNT_MISMATCH_SHORT_1CENT     ⇒ TRADE_SUCCESS + 金额 -0.01
 *   PAY_AMOUNT_MISMATCH_OVER_1YUAN      ⇒ TRADE_SUCCESS + 金额 +1.00
 *   PAY_AMOUNT_MISMATCH_ZERO            ⇒ TRADE_SUCCESS + 金额 0.00
 *   NORMAL_DELAY_*                      ⇒ WAIT_BUYER_PAY
 * </pre>
 * **无活动行且订单已关（status 4/5）** ⇒ TRADE_CLOSED（唯一能确定答的非夹具事实）；
 * **其余一律失败关闭（回 {@code null}，调用方转 409 CHANNEL_UNAVAILABLE）**——
 * ⛔ 不静默调真渠道、⛔ 未标注场景不猜、⛔ 台账不可读也不猜。
 *
 * <p>只在 {@code mall.ops.pay-query.channel=local} 时存在（yml 未落该键 ⇒ 缺省只有显式属性开启的
 * 演示/IT 环境有它；生产换真通道实现时替换本 bean，⛔ 不靠改主流程）。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.pay-query.channel", havingValue = "local")
public class LocalStubPayQuery {

    @Autowired
    private DataSource dataSource;

    /** 查单事实（金额用 BigDecimal，出参转十进制字符串；⛔ 禁浮点比较）。null = 无事实，调用方失败关闭。 */
    public record PayQueryFact(String tradeStatus, BigDecimal amount) {
    }

    /** 查一笔单的通道事实；查不了 ⇒ null（fail-closed，⛔ 不猜）。 */
    public PayQueryFact query(long orderId, BigDecimal localPayAmount, Integer orderStatus) {
        String scenario = activeScenario(orderId);
        if (scenario == null) {
            if (orderStatus != null && (orderStatus == 4 || orderStatus == 5)) {
                return new PayQueryFact("TRADE_CLOSED", localPayAmount);
            }
            return null;
        }
        if (localPayAmount == null) {
            return null;
        }
        return switch (scenario) {
            case "A_CALLBACK_LOST_PLAIN", "A_CALLBACK_LOST_DUPLICATE", "A_CALLBACK_LOST_ORDER_CANCELLED",
                 "A_TX_ROLLBACK_STOCK_SHORT", "A_TX_ROLLBACK_INTEGRAL_FAIL" ->
                    new PayQueryFact("TRADE_SUCCESS", localPayAmount);
            case "PAY_AMOUNT_MISMATCH_SHORT_1CENT" ->
                    new PayQueryFact("TRADE_SUCCESS", localPayAmount.subtract(new BigDecimal("0.01")));
            case "PAY_AMOUNT_MISMATCH_OVER_1YUAN" ->
                    new PayQueryFact("TRADE_SUCCESS", localPayAmount.add(BigDecimal.ONE));
            case "PAY_AMOUNT_MISMATCH_ZERO" ->
                    new PayQueryFact("TRADE_SUCCESS", new BigDecimal("0.00"));
            case "NORMAL_DELAY_WAITING_BUYER", "NORMAL_DELAY_TRADE_CREATED" ->
                    new PayQueryFact("WAIT_BUYER_PAY", localPayAmount);
            default -> null;
        };
    }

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
