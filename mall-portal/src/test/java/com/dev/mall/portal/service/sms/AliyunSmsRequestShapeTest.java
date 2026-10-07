package com.dev.mall.portal.service.sms;

import com.aliyuncs.CommonRequest;
import com.aliyuncs.exceptions.ClientException;
import com.aliyuncs.http.MethodType;
import com.dev.mall.common.exception.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 批232：dysmsapi **投递接线**的离线判据（契约 {@code E:\java-agent\mall-agent-web\plan\06} §10 第 4 步）。
 *
 * <p>🔴 这支判据的边界要说实话：本机无网、也没有凭据，所以<b>真发没发短信这件事这里一条都证不了</b>。
 * 能钉死的是三段：① 我们交给 SDK 的<b>请求形状</b>（域名/版本/动作名/四个参数名，写错任一个都会红）；
 * ② {@code Code != OK} 一定按失败处理（含响应体不是 JSON、body 为空这两种）；
 * ③ 失败会走 {@link AliyunSmsChannel} 外面那圈重试/降级，⛔ 且**手机号与凭据都不进异常文案**
 * （文案会经 warn 落进日志）。
 *
 * <p>⛔ 反过来，这里<b>不许</b>出现任何"期望签名"或"期望响应"的自造值 —— 那正是本类当年拒收手写签名的理由
 * （自己给自己出一个期望值＝恒真断言）。签名整件事在 SDK 里，本判据只验我们喂给它的那份请求。
 */
class AliyunSmsRequestShapeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 配齐四样凭据的通道（凭据值是假的，只是让 ensureUsable 放行）；`responses` 里的每条 = 一次 execute 的返回 */
    private static AliyunSmsChannel channelWith(Deque<String> responses, AtomicInteger calls, Map<String, String> extra) {
        AliyunSmsChannel channel = new AliyunSmsChannel() {
            @Override
            protected String execute(CommonRequest request) {
                calls.incrementAndGet();
                if (responses == null) {
                    throw new IllegalStateException("本判据里这条测试不该走到 execute");
                }
                String next = responses.poll();
                if (next == null) {
                    throw new IllegalStateException("execute 被多调了一次（responses 已空）");
                }
                return next;
            }
        };
        ReflectionTestUtils.setField(channel, "accessKeyId", "ak-id");
        ReflectionTestUtils.setField(channel, "accessKeySecret", "ak-secret");
        ReflectionTestUtils.setField(channel, "signName", "mall测试签名");
        ReflectionTestUtils.setField(channel, "templateCode", "SMS_0001");
        ReflectionTestUtils.setField(channel, "region", "cn-hangzhou");
        ReflectionTestUtils.setField(channel, "endpoint", "dysmsapi.aliyuncs.com");
        ReflectionTestUtils.setField(channel, "templateParamKey", "code");
        ReflectionTestUtils.setField(channel, "retryBackoffBaseMs", 1L);
        if (extra != null) {
            extra.forEach((k, v) -> ReflectionTestUtils.setField(channel, k, v));
        }
        return channel;
    }

    @Test
    @DisplayName("请求形状逐字：POST + dysmsapi.aliyuncs.com + 2017-05-25 + SendSms + 四个入参名")
    void requestShapeIsPinned() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AliyunSmsChannel channel = channelWith(null, calls, null);

        CommonRequest request = channel.buildRequest("19900001111", "123456");
        assertThat(request.getSysMethod()).isEqualTo(MethodType.POST);
        assertThat(request.getSysDomain()).isEqualTo("dysmsapi.aliyuncs.com");
        assertThat(request.getSysVersion()).as("API 版本钉死，配错不会报错只会拿到看不懂的响应").isEqualTo("2017-05-25");
        assertThat(request.getSysAction()).isEqualTo("SendSms");

        Map<String, String> q = request.getSysQueryParameters();
        assertThat(q).containsOnlyKeys("PhoneNumbers", "SignName", "TemplateCode", "TemplateParam");
        assertThat(q.get("PhoneNumbers")).isEqualTo("19900001111");
        assertThat(q.get("SignName")).isEqualTo("mall测试签名");
        assertThat(q.get("TemplateCode")).isEqualTo("SMS_0001");
        assertThat(JSON.readTree(q.get("TemplateParam")).path("code").asText())
                .as("TemplateParam 是一段 JSON 文本塞进 query").isEqualTo("123456");
        assertThat(calls.get()).as("组请求这一段不发网络").isZero();
    }

    @Test
    @DisplayName("template-param-key 真读配置：模板变量名换了，JSON 那个键跟着换（这一格是控制台里定的，本仓证不了）")
    void templateParamKeyIsConfigurable() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AliyunSmsChannel channel = channelWith(null, calls, Map.of("templateParamKey", "smsCode"));
        String param = channel.buildRequest("19900001111", "abc").getSysQueryParameters().get("TemplateParam");
        assertThat(JSON.readTree(param).path("smsCode").asText()).isEqualTo("abc");
        assertThat(JSON.readTree(param).has("code")).as("换键之后旧键不许还在").isFalse();
    }

    @Test
    @DisplayName("凭据里带引号/花括号也必须编成合法 JSON —— 这条钉的是「不许手拼字符串」")
    void templateParamIsEscapedNotConcatenated() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AliyunSmsChannel channel = channelWith(null, calls, null);
        String evil = "1\",\"x\":\"b";
        String param = channel.buildRequest("19900001111", evil).getSysQueryParameters().get("TemplateParam");
        assertThat(JSON.readTree(param).path("code").asText())
                .as("手拼的话这一条会变成一个多出来的键 x").isEqualTo(evil);
    }

    @Test
    @DisplayName("Code=OK ⇒ 提交成功不抛；非 OK ⇒ 走满 3 次重试再统一失败，且异常文案里没有手机号也没有凭据")
    void okCodePassesAndOthersFailWithoutLeakingSecrets() {
        Deque<String> responses = new ArrayDeque<>();
        responses.add("{\"Code\":\"OK\",\"RequestId\":\"R-1\"}");
        AtomicInteger calls = new AtomicInteger();
        AliyunSmsChannel channel = channelWith(responses, calls, null);
        assertThatCode(() -> channel.send("19900001111", "pwd-reset", "SECRET-TOKEN"))
                .as("OK 那一发必须安静通过").doesNotThrowAnyException();
        assertThat(calls.get()).as("成功只发一次，不许再重试").isEqualTo(1);

        responses.add("{\"Code\":\"isv.SMS_SIGNATURE_ILLEGAL\",\"Message\":\"签名不合法\"}");
        responses.add("{\"Code\":\"isv.SMS_SIGNATURE_ILLEGAL\",\"Message\":\"签名不合法\"}");
        responses.add("{\"Code\":\"isv.SMS_SIGNATURE_ILLEGAL\",\"Message\":\"签名不合法\"}");
        assertThatThrownBy(() -> channel.send("19900001111", "pwd-reset", "SECRET-TOKEN"))
                .isInstanceOf(ApiException.class)
                .hasMessage("短信发送失败，请稍后重试");
        assertThat(calls.get()).as("非 OK 也算失败 ⇒ 走满 06 §6 那三趟").isEqualTo(4);
    }

    @Test
    @DisplayName("响应体不是 JSON / body 为空 / 没有 Code ⇒ 一律按失败处理（⛔ 不许读成成功）")
    void unreadableBodyIsFailure() {
        AtomicInteger calls = new AtomicInteger();
        AliyunSmsChannel channel = channelWith(new ArrayDeque<>(), calls, null);
        assertThat(channel.readCode("<html>502 Bad Gateway</html>")).as("不是 JSON ⇒ null").isNull();
        assertThat(channel.readCode("")).isNull();
        assertThat(channel.readCode(null)).isNull();
        assertThat(channel.readCode("{\"RequestId\":\"R-2\"}")).as("没有 Code 也算读不出").isNull();
        assertThat(channel.readCode("{\"Code\":\"OK\"}")).isEqualTo("OK");
    }

    @Test
    @DisplayName("SDK 抛 ClientException（配额/网络那一族）⇒ 走满重试后统一失败，异常里只留 ErrCode")
    void clientExceptionGoesThroughRetryAndDegrades() {
        AtomicInteger calls = new AtomicInteger();
        AliyunSmsChannel channel = new AliyunSmsChannel() {
            @Override
            protected String execute(CommonRequest request) {
                calls.incrementAndGet();
                throw new IllegalStateException("dysmsapi 调用失败 ErrCode=SDK.HttpError",
                        new ClientException("SDK.HttpError", "connect timed out"));
            }
        };
        ReflectionTestUtils.setField(channel, "accessKeyId", "ak-id");
        ReflectionTestUtils.setField(channel, "accessKeySecret", "ak-secret");
        ReflectionTestUtils.setField(channel, "signName", "s");
        ReflectionTestUtils.setField(channel, "templateCode", "SMS_0001");
        ReflectionTestUtils.setField(channel, "region", "cn-hangzhou");
        ReflectionTestUtils.setField(channel, "endpoint", "dysmsapi.aliyuncs.com");
        ReflectionTestUtils.setField(channel, "templateParamKey", "code");
        ReflectionTestUtils.setField(channel, "retryBackoffBaseMs", 1L);

        assertThatThrownBy(() -> channel.send("19900001111", "register", "123456"))
                .isInstanceOf(ApiException.class)
                .hasMessage("短信发送失败，请稍后重试");
        assertThat(calls.get()).as("重试 3 次（06 §6 那圈外壳没被这次接线顶掉）").isEqualTo(3);
    }
}
