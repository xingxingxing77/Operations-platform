package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.portal.service.pay.LocalStubPayQuery;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 主动查单口（04 §B1）：mall-ai 检测器的「外部支付事实」证据源。
 *
 * <p>🔴 它是**只读事实口**：不改订单、不落地支付 —— 与 {@code AlipayServiceImpl.query} 的
 * 「查单成功即 paySuccessByOrderSn」副作用**刻意不同**（检测器查单不能把要看的异常修掉）；
 * 分流判定（TRADE_SUCCESS + 金额一致 ⇒ 真实异常）由检测器按同一口径自做。
 *
 * <p>主键贯穿（v1.5）：`order_sn` 无唯一键 ⇒ 命中多条取最新；响应以 `order_id` 为首字段；
 * `orderId` 推荐同传，服务端校验二者指向同一订单（不一致 ⇒ 409 ORDER_IDENTITY_MISMATCH）。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭 ⇒ 路由不注册（404 语义）。
 * 路径在 `/internal/**` 下 ⇒ {@code InternalAuthInterceptor} 自动要 {@code X-Mall-Internal-Token}。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsPayQueryController", description = "MallOps 主动查单（内部接口，服务间调用）")
@RequestMapping("/internal/ops/payments")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsPayQueryController {

    private static final IErrorCode ORDER_NOT_FOUND = error(404, "ORDER_NOT_FOUND");
    private static final IErrorCode ORDER_IDENTITY_MISMATCH = error(409, "ORDER_IDENTITY_MISMATCH");
    private static final IErrorCode CHANNEL_UNAVAILABLE = error(409, "CHANNEL_UNAVAILABLE");

    @Autowired
    private OmsOrderMapper orderMapper;

    /** local 查单桩；通道未配/桩未启时缺席 ⇒ 本口对任何单都回 409（失败关闭） */
    @Autowired(required = false)
    private LocalStubPayQuery localStubPayQuery;

    /** 主动查单：返回该单的通道事实快照（只读；通道不可用 ⇒ 409，⛔ 不静默调真渠道） */
    @Operation(summary = "主动查单（内部接口：需 X-Mall-Internal-Token；local 走查单桩）")
    @RequestMapping(value = "/active-query", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> activeQuery(@RequestParam("orderSn") String orderSn,
                                                         @RequestParam(value = "orderId", required = false) Long orderId) {
        OmsOrderExample example = new OmsOrderExample();
        example.createCriteria().andOrderSnEqualTo(orderSn).andDeleteStatusEqualTo(0);
        example.setOrderByClause("id DESC");
        List<OmsOrder> orders = orderMapper.selectByExample(example);
        if (orders.isEmpty()) {
            return fail(ORDER_NOT_FOUND, "该订单号查无订单或已删：" + orderSn);
        }
        OmsOrder order = orders.get(0);
        if (orderId != null && !orderId.equals(order.getId())) {
            return fail(ORDER_IDENTITY_MISMATCH,
                    "orderSn=" + orderSn + " 指向 id=" + order.getId() + "，与传入 orderId=" + orderId + " 不一致");
        }
        if (localStubPayQuery == null) {
            return fail(CHANNEL_UNAVAILABLE, "通道未配/桩未启（local 桩需 mall.ops.pay-query.channel=local）");
        }
        LocalStubPayQuery.PayQueryFact fact =
                localStubPayQuery.query(order.getId(), order.getPayAmount(), order.getStatus());
        if (fact == null) {
            return fail(CHANNEL_UNAVAILABLE, "该单无夹具匹配（失败关闭，⛔ 不静默调真渠道）");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getId());
        data.put("order_sn", order.getOrderSn());
        data.put("trade_status", fact.tradeStatus());
        data.put("amount", fact.amount() == null ? null : fact.amount().toPlainString());
        data.put("currency", "CNY");
        data.put("channel", "local_stub");
        data.put("queried_at", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        return CommonResult.success(data);
    }

    /** 业务码失败（404/409 的语义码走 message 前缀，形制照契约 §B1） */
    private static <T> CommonResult<T> fail(IErrorCode code, String detail) {
        CommonResult<T> result = CommonResult.failed(code);
        result.setMessage(code.getMessage() + "：" + detail);
        return result;
    }

    private static IErrorCode error(long code, String message) {
        return new IErrorCode() {
            @Override
            public long getCode() {
                return code;
            }

            @Override
            public String getMessage() {
                return message;
            }
        };
    }
}
