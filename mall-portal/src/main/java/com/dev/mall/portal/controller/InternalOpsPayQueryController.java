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
 * MallOps 主动查单口：为 mall-ai 检测器提供"外部支付事实"的只读证据源。
 *
 * <p>本口<b>只读、无副作用</b>：不改订单、不落地支付——与 {@code AlipayServiceImpl.query} 的
 * "查单成功即 paySuccessByOrderSn"副作用刻意不同（检测器查单不能顺手把要观察的异常修掉）；
 * 是否构成真实异常（如 TRADE_SUCCESS 且金额一致）由检测器自行判定。
 *
 * <p>{@code order_sn} 没有唯一索引，命中多条时取最新一条；响应以 {@code order_id} 为首字段，
 * 建议调用方同传 {@code orderId}，服务端校验二者指向同一订单（不一致返回 409 ORDER_IDENTITY_MISMATCH）。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：开关关闭时路由不注册（表现为 404）。
 * 路径在 {@code /internal/**} 下，由 {@code InternalAuthInterceptor} 统一校验内部令牌 {@code X-Mall-Internal-Token}。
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

    /** local 查单桩；通道未配置或桩未启用时本 bean 缺席，此时任何查单都返回 409（失败关闭）。 */
    @Autowired(required = false)
    private LocalStubPayQuery localStubPayQuery;

    /** 主动查单：返回该订单的通道事实快照。只读；通道不可用时返回 409，绝不静默改调真实支付渠道。 */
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

    /** 业务码失败：404/409 的语义码放在 message 前缀，后接具体原因。 */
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
