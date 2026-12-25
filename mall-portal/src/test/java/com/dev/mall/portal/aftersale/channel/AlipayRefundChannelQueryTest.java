package com.dev.mall.portal.aftersale.channel;

import com.dev.mall.portal.aftersale.channel.AlipayRefundChannel;

import com.alibaba.fastjson.JSONObject;
import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实退款通道（支付宝）的查单决策表：给定 {@code alipay.trade.fastpay.refund.query} 的几种响应形状，验证通道各自的判定。
 *
 * <p><b>本类量的是代码形状，不是通道行为。</b>支付宝三样凭据不配置、{@code alipay.refund.enabled} 保持
 * {@code false}，所以这里用 mock 出来的 {@code AlipayClient}：给定四种响应形状 ⇒ 看通道答什么。
 * 结论一律要标「<b>通道未验</b>」——它证明「我方拿到这种形状时会这么判」，不证明支付宝真会回这种形状。
 *
 * <p><b>决策表只有一个确定信号</b>（依据支付宝官方文档）：
 * {@code alipay.trade.fastpay.refund.query} 返回 {@code refund_status=REFUND_SUCCESS} 才算退成功；
 * <b>接口回 10000 只代表"这次查询本身成功了"</b>，不代表退款成功 —— 官方明写「{@code out_request_no}
 * 与退款时不一致时照样回 10000 success，但没有具体退款信息」，且「退款后 10 秒内查询可能还没处理成功、
 * 后面又处理成功」。⇒ 除那一个字面量之外的一切（无 {@code refund_status}、别的值、接口失败、SDK 异常）
 * 都只能答「说不清」即 {@code null}，不许答成"明确没退成"。
 *
 * <p><b>为什么保守方向不会把钱办错</b>：{@code TRUE} 与 {@code null}/{@code FALSE} 在调用侧的分岔只有一处
 * （{@code AlipayRefundServiceImpl:112-121}：答 TRUE 就只回填不重发，其余按<b>同一枚</b>
 * {@code out_request_no} 重发），而支付宝按 {@code out_request_no} 去重 ⇒ 多问一次不会二次出钱，
 * 但把「说不清」读成「已退成功」会直接写出 {@code refund_status=1} 的假账。
 *
 * <p><b>②③④⑤⑥ 五条在修复前就是通过的</b>（原 {@code queryRefunded} 恒返回 {@code null} 恰好满足它们）⇒
 * 这五条断言的有效性靠故意改坏实现来检验：把 {@code isSuccess()} 当作已退成功、摘掉 {@code try/catch}、
 * 把 {@code out_request_no} 写歪、把接口失败答成 {@code FALSE}，任何一种改坏都必须让对应用例失败；
 * 修复前就能抓到旧缺陷的只有 ①。
 */
class AlipayRefundChannelQueryTest {

    /** 官方文档里这个接口的枚举只有一个成功值；必须逐值精确匹配（不能改成 contains/equalsIgnoreCase，用例 ⑥ 验证的就是这条） */
    private static final String REFUND_SUCCESS = "REFUND_SUCCESS";

    private AlipayClient client;
    private AlipayRefundChannel channel;
    private RefundContext context;

    @BeforeEach
    void setUp() {
        client = mock(AlipayClient.class);
        channel = new AlipayRefundChannel();
        // 只注入 alipayClient：查单这一跳不读开关也不读凭据（开关挡在服务侧 ensureUsable()，见 :67）
        ReflectionTestUtils.setField(channel, "alipayClient", client);
        context = new RefundContext();
        context.setApplyId(991234L);
        context.setOrderSn("IT-SN-991234");
        context.setRefundTradeNo("RF991234-1");
        context.setRefundAmount(new BigDecimal("12.33"));
    }

    /** 查询成功的响应（subCode 留空 ⇒ 这枚 SDK 的 isSuccess() 为真，各用例自行断言验证） */
    private static AlipayTradeFastpayRefundQueryResponse queried(String refundStatus) {
        AlipayTradeFastpayRefundQueryResponse response = new AlipayTradeFastpayRefundQueryResponse();
        response.setCode("10000");
        response.setMsg("Success");
        response.setRefundStatus(refundStatus);
        return response;
    }

    @Test
    @DisplayName("① 查单确认已退 ⇒ 答 TRUE，且请求用的是退款查询接口、两枚号与退款时逐字相同")
    void confirmedRefundIsReportedTrue() throws Exception {
        AlipayTradeFastpayRefundQueryResponse response = queried(REFUND_SUCCESS);
        // 夹具自证：这枚 SDK 的 isSuccess() 读的是 subCode 空不空，不是 code
        assertThat(response.isSuccess()).isTrue();
        when(client.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(response);

        assertThat(channel.queryRefunded(context)).isTrue();

        ArgumentCaptor<AlipayTradeFastpayRefundQueryRequest> captor =
                ArgumentCaptor.forClass(AlipayTradeFastpayRefundQueryRequest.class);
        org.mockito.Mockito.verify(client).execute(captor.capture());
        assertThat(captor.getValue().getApiMethodName()).isEqualTo("alipay.trade.fastpay.refund.query");
        JSONObject biz = JSONObject.parseObject(captor.getValue().getBizContent());
        assertThat(biz.getString("out_trade_no")).isEqualTo("IT-SN-991234");
        assertThat(biz.getString("out_request_no")).isEqualTo("RF991234-1");
    }

    @Test
    @DisplayName("② 接口成功但响应里没有 refund_status ⇒ 说不清（10000 ≠ 退款成功，这是本接口最容易写错的一格）")
    void successWithoutRefundStatusIsNotConfirmation() throws Exception {
        AlipayTradeFastpayRefundQueryResponse response = queried(null);
        assertThat(response.isSuccess()).isTrue();
        when(client.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(response);

        assertThat(channel.queryRefunded(context)).isNull();
    }

    @Test
    @DisplayName("③ refund_status 是别的值（退款处理中）⇒ 说不清，⛔ 不许答成「没退成」")
    void otherRefundStatusIsNotConfirmation() throws Exception {
        AlipayTradeFastpayRefundQueryResponse response = queried("PROCESSING");
        assertThat(response.isSuccess()).isTrue();
        when(client.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(response);

        assertThat(channel.queryRefunded(context)).isNull();
    }

    @Test
    @DisplayName("④ 查单接口自己失败（sub_code 非空）⇒ 说不清：查询失败不是「这笔没退出去」的证据")
    void failedQueryStaysUnsure() throws Exception {
        AlipayTradeFastpayRefundQueryResponse response = new AlipayTradeFastpayRefundQueryResponse();
        response.setCode("40004");
        response.setMsg("Business Failed");
        response.setSubCode("ACQ.SYSTEM_ERROR");
        response.setSubMsg("系统繁忙");
        response.setRefundStatus(REFUND_SUCCESS);
        assertThat(response.isSuccess()).isFalse();
        when(client.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(response);

        // 连 refund_status 都带着成功值也不许信：接口层已经说了这次查询不成立
        assertThat(channel.queryRefunded(context)).isNull();
    }

    @Test
    @DisplayName("⑤ SDK 抛异常（网络/签名断在中途）⇒ 答 null 且⛔ 不外抛：抛出去会把整条退款请求炸在 :112 那一跳")
    void channelExceptionBecomesUnsureNotAnError() throws Exception {
        when(client.execute(any(AlipayTradeFastpayRefundQueryRequest.class)))
                .thenThrow(new AlipayApiException("模拟连接中断"));

        assertThatCode(() -> channel.queryRefunded(context)).doesNotThrowAnyException();
        assertThat(channel.queryRefunded(context)).isNull();
    }

    @Test
    @DisplayName("⑥ 字面量必须逐值相等：小写、带空格、只含子串的成功值一律不算确认（防「含 refund_success 就答 TRUE」）")
    void onlyExactLiteralCountsAsConfirmed() throws Exception {
        for (String nearMiss : new String[]{"refund_success", " REFUND_SUCCESS", "REFUND_SUCCESS ", "NOT_REFUND_SUCCESS"}) {
            AlipayTradeFastpayRefundQueryResponse response = queried(nearMiss);
            assertThat(response.isSuccess()).isTrue();
            when(client.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(response);

            assertThat(channel.queryRefunded(context))
                    .as("refund_status=%s 时不许答成已退成功", "[" + nearMiss + "]")
                    .isNull();
        }
    }
}
