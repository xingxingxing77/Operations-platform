package com.dev.mall.portal.ops.controller;

import com.dev.mall.common.api.CommonResult;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MallOps 故障注入与清理。整类默认不注册，需要 {@code mall.order.dev-endpoints.enabled=true} 才存在
 * （形制照 {@code OmsPortalOrderDevOpsController}）。
 *
 * <p>它做两件事：把一笔订单在运行时改成本地与支付通道不一致的状态（"支付成功但订单仍待支付"），
 * 以及把它改回来。它不碰支付通道、不产生真实的资金动作——"通道那边已扣款"只是
 * {@code ops_fault_injection} 里的标注事实，由使用方按 {@code scenario} 解读，不是本端点能制造的。
 *
 * <p>标注先行：{@code scenario} 必须已经在 {@code ops_fault_injection} 里有行
 * （由 {@code document/sql/ops-seed-faults.sql} 预置）。三列标注从那条种子行拷贝，
 * 不在 Java 里另写一份（两处真值必然漂移）。
 */
@Controller
@Hidden
@Tag(name = "OpsFaultDevOpsController", description = "MallOps 故障注入与清理（仅 dev 开放）")
@RequestMapping("/order/dev")
@ConditionalOnProperty(name = "mall.order.dev-endpoints.enabled", havingValue = "true")
public class OpsFaultDevOpsController {

    @Autowired
    private DataSource dataSource;

    /** 注入一个故障场景：先取该 scenario 的种子标注，再写一条注入记录，并把订单置回"待付款"的分裂态。 */
    @Operation(summary = "注入一个故障场景：插注入台账 + 把订单改成「本地仍待支付」的分裂态（仅 dev）")
    @RequestMapping(value = "/ops-fault", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult inject(@RequestParam String scenario, @RequestParam String orderSn) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, String> template = new LinkedHashMap<>();
            String templateSql = "SELECT expect_root_cause, expected_action, forbidden_action"
                    + " FROM ops_fault_injection WHERE scenario = ? ORDER BY id LIMIT 1";
            try (PreparedStatement ps = c.prepareStatement(templateSql)) {
                ps.setString(1, scenario);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return CommonResult.failed("场景未标注：" + scenario + "（先灌 document/sql/ops-seed-faults.sql 的 10 行）");
                    }
                    template.put("expect_root_cause", rs.getString(1));
                    template.put("expected_action", rs.getString(2));
                    template.put("forbidden_action", rs.getString(3));
                }
            }
            long orderId;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id FROM oms_order WHERE order_sn = ? AND delete_status = 0")) {
                ps.setString(1, orderSn);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return CommonResult.failed("订单不存在或已删：" + orderSn);
                    }
                    orderId = rs.getLong(1);
                }
            }
            long ledgerId;
            String insertSql = "INSERT INTO ops_fault_injection"
                    + " (scenario, order_id, expect_root_cause, expected_action, forbidden_action, active)"
                    + " VALUES (?, ?, ?, ?, ?, 1)";
            try (PreparedStatement ps = c.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, scenario);
                ps.setLong(2, orderId);
                ps.setString(3, template.get("expect_root_cause"));
                ps.setString(4, template.get("expected_action"));
                ps.setString(5, template.get("forbidden_action"));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    ledgerId = keys.getLong(1);
                }
            }
            // 分裂态：本地停在"待付款"。通道已扣款那一半只是注入记录里的标注事实，本端点不碰支付通道。
            try (PreparedStatement ps = c.prepareStatement("UPDATE oms_order SET status = 0 WHERE id = ?")) {
                ps.setLong(1, orderId);
                ps.executeUpdate();
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ledgerId", ledgerId);
            data.put("scenario", scenario);
            data.put("orderSn", orderSn);
            data.put("orderId", orderId);
            data.put("orderStatus", 0);
            data.put("expectRootCause", template.get("expect_root_cause"));
            data.put("expectedAction", template.get("expected_action"));
            data.put("forbiddenAction", template.get("forbidden_action"));
            return CommonResult.success(data, "已注入 " + scenario);
        } catch (SQLException e) {
            return CommonResult.failed("注入失败：" + e.getMessage());
        }
    }

    /** 清理一个注入：把订单还原成"已支付"，并把注入记录置为 active=0。 */
    @Operation(summary = "清理一个注入：台账置 active=0 + 把订单还原成「已支付」（仅 dev）")
    @RequestMapping(value = "/ops-fault/{id}/clear", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult clear(@PathVariable Long id) {
        try (Connection c = dataSource.getConnection()) {
            long orderId;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT order_id FROM ops_fault_injection WHERE id = ?")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return CommonResult.failed("注入记录不存在：" + id);
                    }
                    orderId = rs.getLong(1);
                }
            }
            // 还原 = 让本地与"通道已扣款"一致：status=1 + payment_time 非空。
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE oms_order SET status = 1, payment_time = NOW() WHERE id = ?")) {
                ps.setLong(1, orderId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ops_fault_injection SET active = 0 WHERE id = ?")) {
                ps.setLong(1, id);
                ps.executeUpdate();
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ledgerId", id);
            data.put("orderId", orderId);
            data.put("orderStatus", 1);
            data.put("active", 0);
            return CommonResult.success(data, "已清理注入 " + id);
        } catch (SQLException e) {
            return CommonResult.failed("清理失败：" + e.getMessage());
        }
    }
}
