package com.dev.mall.portal.ops.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.portal.payment.channel.PayQueryChannel;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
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
 * MallOps 主动查单口：为 mall-ai 检测器提供"外部支付事实"的只读证据源（P4-3 起通道可插拔）。
 *
 * <p>本口<b>只读、无副作用</b>：不改订单、不落地支付——与 {@code AlipayServiceImpl.query} 的
 * "查单成功即 paySuccessByOrderSn"副作用刻意不同（检测器查单不能顺手把要观察的异常修掉）；
 * 是否构成真实异常（如 TRADE_SUCCESS 且金额一致）由检测器自行判定。
 *
 * <p><b>通道 = {@code PayQueryChannel} 接口的互斥实现</b>（{@code local} 桩 / {@code alipay} 真通道 /
 * {@code replay} 录制回放），由 {@code mall.ops.pay-query.channel} 选路，配置缺省 = 无通道 =
 * 整口 409 失败关闭——这不是缺陷，是不猜的口径。响应里的 {@code channel} 是通道自报名、
 * {@code channel_tier} 是诚实档位（桩/未验/回放/已验，P4-3 起，语义见接口类注）。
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

    /** 档位登记表（静态、诚实标注）：与各通道实现类里的 tier() 逐字一致；翻「已验」时三处同步改。 */
    private static final List<Map<String, String>> CHANNEL_REGISTRY = List.of(
            channel("local", "桩", "本地事实源（ops_fault_injection 注入行 + 已关单），不算通道"),
            channel("alipay", "未验", "代码面完整；本环境刻意不配真凭据，真通道从未跑通"),
            channel("replay", "回放", "回放录制件（document/fixtures/pay-query-replay-sample.jsonl），非实时事实"));

    @Autowired
    private OmsOrderMapper orderMapper;

    /** 查单通道（互斥实现按配置三选一）；未配置时缺席，此时任何查单都返回 409（失败关闭）。 */
    @Autowired
    private ObjectProvider<PayQueryChannel> payQueryChannel;

    /** 主动查单：返回该订单的通道事实快照。只读；通道不可用时返回 409，绝不静默改调真实支付渠道。 */
    @Operation(summary = "主动查单（内部接口：需 X-Mall-Internal-Token；通道按 mall.ops.pay-query.channel 选）")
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
        PayQueryChannel channel = payQueryChannel.getIfAvailable();
        if (channel == null) {
            return fail(CHANNEL_UNAVAILABLE, "查单通道未配置（mall.ops.pay-query.channel：local/alipay/replay 三选一）");
        }
        try {
            channel.ensureUsable();
        } catch (IllegalStateException ex) {
            return fail(CHANNEL_UNAVAILABLE, channel.name() + "：" + ex.getMessage());
        }
        PayQueryChannel.Fact fact = channel.query(order.getId(), order.getOrderSn(),
                order.getPayAmount(), order.getStatus());
        if (fact == null) {
            return fail(CHANNEL_UNAVAILABLE, "该单无通道事实（失败关闭，⛔ 不静默换通道）");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getId());
        data.put("order_sn", order.getOrderSn());
        data.put("trade_status", fact.tradeStatus());
        data.put("amount", fact.amount() == null ? null : fact.amount().toPlainString());
        data.put("currency", "CNY");
        data.put("channel", channel.name());
        data.put("channel_tier", channel.tier());
        data.put("queried_at", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        return CommonResult.success(data);
    }

    /** 通道档位登记（UI 通道档位的数据源，P4-3）：静态全集 + 当前生效通道；只读。 */
    @Operation(summary = "查单通道档位登记（内部接口：需 X-Mall-Internal-Token；前端仓按它渲染档位标）")
    @RequestMapping(value = "/channels", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> channels() {
        PayQueryChannel channel = payQueryChannel.getIfAvailable();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("channels", CHANNEL_REGISTRY);
        data.put("active", channel == null ? null : channel.name());
        data.put("active_tier", channel == null ? null : channel.tier());
        return CommonResult.success(data);
    }

    private static Map<String, String> channel(String name, String tier, String note) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("tier", tier);
        row.put("note", note);
        return row;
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
