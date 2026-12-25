package com.dev.mall.admin.ops.observability;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderOperateHistoryMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;
import com.dev.mall.model.OmsOrderOperateHistoryExample;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 订单维度的链路时间线，供运维诊断页面消费：订单 + 操作历史 + 售后 + ops 事件 + 执行。
 *
 * <p>在 mall-admin 侧读时组装：复用 {@code Oms*Mapper}，ops_* 表走裸 JDBC 只读；不引入新的业务判定。
 *
 * <p>{@code order_sn} 没有唯一键约束，命中多条时取最新一条（id 最大）并回显 {@code matched} 条数；
 * 前端须对 {@code matched > 1} 显式警示，修复/诊断上下文一律以 {@code order_id} 定位。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：开关关闭时路由不注册（请求得到 404）。
 * {@code /ops/**} 在 admin 登录校验范围内，调用需持有效 Sa-Token 会话。
 */
@Controller
@Hidden
@Tag(name = "OpsTraceController", description = "MallOps 链路查询（订单维度时间线）")
@RequestMapping("/ops/orders")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsTraceController {

    private static final IErrorCode ORDER_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "ORDER_NOT_FOUND";
        }
    };

    @Autowired
    private DataSource dataSource;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private OmsOrderOperateHistoryMapper historyMapper;

    /** 按订单号组装时间线：五段（order/history/returns/incidents/executions）+ matched 回显 */
    @Operation(summary = "链路时间线（订单维度；order_sn 命中多条时返回 409 + 候选，不取最新）")
    @RequestMapping(value = "/{orderSn}/timeline", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> timeline(@PathVariable("orderSn") String orderSn) {
        OmsOrderExample orderExample = new OmsOrderExample();
        orderExample.createCriteria().andOrderSnEqualTo(orderSn);
        orderExample.setOrderByClause("id ASC");
        List<OmsOrder> orders = orderMapper.selectByExample(orderExample);
        if (orders.isEmpty()) {
            return CommonResult.failed(ORDER_NOT_FOUND);
        }
        if (orders.size() > 1) {
            // L1b：order_sn 不是唯一键。旧实现取 id 最大的一条并标 matched，
            // 等于让"最新"冒充"唯一"——那正是串单排查里最危险的一种掩盖。
            // 改造后：409 + 全部候选，调用方改用 order_id 再查（或走 /ops/observability/orders/resolve）。
            List<Map<String, Object>> candidates = new ArrayList<>();
            for (OmsOrder candidate : orders) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("order_id", candidate.getId());
                row.put("order_sn", candidate.getOrderSn());
                row.put("create_time", candidate.getCreateTime());
                candidates.add(row);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("matched", orders.size());
            data.put("candidates", candidates);
            data.put("order_sn", orderSn);
            return CommonResult.failed(409L, "ORDER_SN_AMBIGUOUS", data);
        }
        OmsOrder order = orders.get(0);

        OmsOrderOperateHistoryExample historyExample = new OmsOrderOperateHistoryExample();
        historyExample.createCriteria().andOrderIdEqualTo(order.getId());
        historyExample.setOrderByClause("id ASC");
        List<OmsOrderOperateHistory> histories = historyMapper.selectByExample(historyExample);

        Map<String, Object> orderView = new LinkedHashMap<>();
        orderView.put("order_id", order.getId());
        orderView.put("order_sn", order.getOrderSn());
        orderView.put("status", order.getStatus());
        orderView.put("pay_type", order.getPayType());
        orderView.put("total_amount", order.getTotalAmount());
        orderView.put("create_time", order.getCreateTime());
        orderView.put("payment_time", order.getPaymentTime());
        orderView.put("delete_status", order.getDeleteStatus());

        List<Map<String, Object>> historyView = new ArrayList<>();
        for (OmsOrderOperateHistory h : histories) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("create_time", h.getCreateTime());
            row.put("operate_man", h.getOperateMan());
            row.put("order_status", h.getOrderStatus());
            row.put("note", h.getNote());
            historyView.add(row);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order", orderView);
        data.put("history", historyView);
        try {
            // 售后段走裸 JDBC：refund_status / refund_trade_no 是后续加列脚本补的列，
            // MyBatis Generator 生成的模型里没有它们（退款链路自己也是裸 SQL 读这两列）
            data.put("returns", jdbcQuery("SELECT id, status, refund_status, refund_trade_no, handle_time,"
                    + " create_time FROM oms_order_return_apply WHERE order_id = ? ORDER BY id ASC",
                    order.getId()));
            data.put("incidents", jdbcQuery("SELECT incident_no, type, severity, status, detected_at,"
                    + " last_seen_at, detect_count FROM ops_incident WHERE order_id = ? OR order_sn = ?"
                    + " ORDER BY id ASC", order.getId(), orderSn));
            data.put("executions", jdbcQuery("SELECT id AS execution_id, plan_id, action, status,"
                    + " outcome_code, finished_at FROM ops_repair_execution WHERE order_id = ?"
                    + " ORDER BY id ASC", order.getId()));
        } catch (SQLException e) {
            return CommonResult.failed("READ_FAILED：" + e.getMessage());
        }
        data.put("matched", orders.size());
        return CommonResult.success(data);
    }

    /** ops_* 表没有 MyBatis Generator 映射，用裸 JDBC 只读；查询值一律走占位符参数。 */
    private List<Map<String, Object>> jdbcQuery(String sql, Object... args) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                List<Map<String, Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i).toLowerCase(), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }
}
