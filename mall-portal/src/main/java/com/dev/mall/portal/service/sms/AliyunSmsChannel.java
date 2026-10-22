package com.dev.mall.portal.service.sms;

import com.aliyuncs.CommonRequest;
import com.aliyuncs.DefaultAcsClient;
import com.aliyuncs.exceptions.ClientException;
import com.aliyuncs.http.MethodType;
import com.aliyuncs.profile.DefaultProfile;
import com.dev.mall.common.exception.Asserts;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 阿里云短信通道（dysmsapi）。投递逻辑已完整接线（真实调用 {@code SendSms}，API 版本 2017-05-25）；
 * 能否真正发出短信取决于外部凭据是否配齐：accessKeyId/Secret、签名、模板码四项留空时
 * {@link #ensureUsable()} 直接报错拒绝（fail-loud），不会静默装作发送成功。
 *
 * <p>走通用包 {@code aliyun-java-sdk-core} 的 {@link CommonRequest}，而不是 dysmsapi 专用 SDK；
 * 请求签名完全交给 SDK，本类不含任何手写密码学代码。只有响应体里的 {@code Code=OK} 才算提交成功，
 * HTTP 200 本身不算（配额耗尽、签名不符时阿里云也回 200）。
 *
 * <p>请求形状与"非 OK 视为失败"的分流有单元测试覆盖（{@code AliyunSmsRequestShapeTest}）；
 * 真实网络投递无法离线验证，需在配好凭据后实测。
 *
 * <p>{@code mall.sms.aliyun.template-param-key}（默认 {@code code}）是阿里云控制台创建模板时
 * 约定的模板变量名，必须与实际模板一致，不能凭"一般都用 code"猜默认值了事。
 *
 * <p>重试与降级也落在本类（服务侧不重复实现）：发送失败重试 {@value #MAX_ATTEMPTS} 次、指数退避；
 * 仍失败则记 error 并计数，连续失败达到 {@value #DEGRADE_AFTER_CONSECUTIVE_FAILURES} 次
 * 后，下一次请求在入口处即被降级拒绝。
 */
@Component
@ConditionalOnProperty(name = "mall.sms.channel", havingValue = "aliyun")
public class AliyunSmsChannel implements SmsChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(AliyunSmsChannel.class);
    /** 编 `TemplateParam` 那段 JSON 与解响应里的 `Code` 用；ObjectMapper 线程安全，没必要每次新建 */
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 第 n 次退避 = base * 2^(n-1)；base 可配是为了让测试不必真睡一秒 */
    @Value("${mall.sms.aliyun.retry-backoff-base-ms:200}")
    private long retryBackoffBaseMs;
    private static final int MAX_ATTEMPTS = 3;
    /** 连续失败到这么多趟，就把入口降级（{@link #ensureUsable()} 开始拒绝），而不是每单都撞一次网络 */
    private static final int DEGRADE_AFTER_CONSECUTIVE_FAILURES = 5;

    @Value("${mall.sms.aliyun.access-key-id:}")
    private String accessKeyId;
    @Value("${mall.sms.aliyun.access-key-secret:}")
    private String accessKeySecret;
    @Value("${mall.sms.aliyun.sign-name:}")
    private String signName;
    @Value("${mall.sms.aliyun.template-code:}")
    private String templateCode;
    /** API 版本与动作名是阿里云接口的固定事实、不是配置项，钉成常量（配错了不会报错，只会静默拿到一份看不懂的响应） */
    static final String API_VERSION = "2017-05-25";
    static final String ACTION_SEND_SMS = "SendSms";
    /** 阿里云这一支的"成功"只看响应体里的 {@code Code}，HTTP 200 不算（配额耗尽/签名不符都回 200） */
    static final String SUCCESS_CODE = "OK";
    /** SendSms 的四个入参名（公开 API 的固定形状；有测试逐字段核对，改错名会测试失败） */
    static final String P_PHONE = "PhoneNumbers";
    static final String P_SIGN = "SignName";
    static final String P_TEMPLATE_CODE = "TemplateCode";
    static final String P_TEMPLATE_PARAM = "TemplateParam";

    @Value("${mall.sms.aliyun.region:cn-hangzhou}")
    private String region;
    @Value("${mall.sms.aliyun.endpoint:dysmsapi.aliyuncs.com}")
    private String endpoint;
    /**
     * 模板变量名。这是唯一无法在代码侧证实的事实（名字由阿里云控制台创建模板时决定），
     * 默认 {@code code} 只是最常见的写法，配好凭据后必须与实际模板核对，不能当作已确认的真值。
     */
    @Value("${mall.sms.aliyun.template-param-key:code}")
    private String templateParamKey;

    private int consecutiveFailures;

    @Override
    public String name() {
        return "aliyun";
    }

    /** 通道可用性检查：凭据四项缺一即报错；连续失败达到阈值后进入临时降级，同样在入口拒绝。 */
    @Override
    public void ensureUsable() {
        if (isBlank(accessKeyId) || isBlank(accessKeySecret) || isBlank(signName) || isBlank(templateCode)) {
            Asserts.fail("短信通道未配置完整（mall.sms.aliyun 的 accessKeyId/accessKeySecret/signName/templateCode "
                    + "四项缺一即不开放），凭据只在 Nacos/环境变量，禁入库");
        }
        if (consecutiveFailures >= DEGRADE_AFTER_CONSECUTIVE_FAILURES) {
            Asserts.fail("短信通道连续 " + consecutiveFailures + " 次投递失败，已临时降级，请稍后再试或联系客服");
        }
    }

    /** 发送验证码短信：先过 {@link #ensureUsable()}，失败按指数退避重试，重试耗尽则计数并抛错。 */
    @Override
    public void send(String telephone, String scene, String credential) {
        ensureUsable();
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                invokeSend(telephone, scene, credential);
                consecutiveFailures = 0;
                return;
            } catch (RuntimeException e) {
                last = e;
                LOGGER.warn("短信投递失败，准备重试 telephone={} scene={} 第 {}/{} 次 异常类型:{}",
                        telephone, scene, attempt, MAX_ATTEMPTS, e.getClass().getName());
                if (attempt < MAX_ATTEMPTS && !sleepBackoff(attempt)) {
                    break; // 退避期间被打断：不再重试，按失败处理（不吞中断信号）
                }
            }
        }
        consecutiveFailures++;
        LOGGER.error("【降级】短信投递连续失败 telephone:{} scene:{} 连续失败趟数:{} 末次异常:{}",
                telephone, scene, consecutiveFailures, last == null ? "unknown" : last.getClass().getName());
        Asserts.fail("短信发送失败，请稍后重试");
    }

    /**
     * 真实投递：组请求（{@link #buildRequest}）→ 发出去（{@link #execute}）→ 只认响应体里的 {@code Code}。
     * 拆成三段是为了让可离线验证的两段（请求形状、非 OK 分流）各自独立可测，
     * 唯一无法离线验证的真实网络调用单独隔离在 {@code execute} 里。
     */
    protected void invokeSend(String telephone, String scene, String credential) {
        String code = readCode(execute(buildRequest(telephone, credential)));
        if (!SUCCESS_CODE.equals(code)) {
            // 日志文案只含场景与 Code，不带手机号与凭据：这条 message 会随 send() 的重试 warn 进入日志，
            // 手机号与凭据明文不允许出现在日志里
            LOGGER.error("【通道】dysmsapi 回非 OK 场景:{} Code:{}", scene, code);
            throw new IllegalStateException("dysmsapi 返回 Code=" + code);
        }
        LOGGER.info("短信已提交给 dysmsapi 场景:{}（注意：提交成功 ≠ 真机送达）", scene);
    }

    /** 包级可见是为了让测试逐字段检查这份请求，而不是只看发送结果 */
    CommonRequest buildRequest(String telephone, String credential) {
        CommonRequest request = new CommonRequest();
        request.setSysMethod(MethodType.POST);
        request.setSysRegionId(region);
        request.setSysDomain(endpoint);
        request.setSysVersion(API_VERSION);
        request.setSysAction(ACTION_SEND_SMS);
        request.putQueryParameter(P_PHONE, telephone);
        request.putQueryParameter(P_SIGN, signName);
        request.putQueryParameter(P_TEMPLATE_CODE, templateCode);
        request.putQueryParameter(P_TEMPLATE_PARAM, templateParam(credential));
        return request;
    }

    /** 模板参数是一段 JSON 文本塞进 query，交给 Jackson 序列化；不手拼字符串（凭据里的引号等字符会破坏 JSON 形状） */
    String templateParam(String credential) {
        try {
            return JSON.writeValueAsString(Collections.singletonMap(templateParamKey, credential));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("模板参数编不成 JSON", e);
        }
    }

    /** 唯一无法离线测试的一段：真实网络调用。测试中以替身覆盖本方法，真实投递行为要等凭据配好后验证 */
    protected String execute(CommonRequest request) {
        DefaultAcsClient client = new DefaultAcsClient(DefaultProfile.getProfile(region, accessKeyId, accessKeySecret));
        try {
            return client.getCommonResponse(request).getData();
        } catch (ClientException e) {
            throw new IllegalStateException("dysmsapi 调用失败 ErrCode=" + e.getErrCode(), e);
        } finally {
            client.shutdown();
        }
    }

    /** 读不出 Code 就返回 null（上层按失败处理）；解析失败不算成功，也不把整份响应体打进日志 */
    String readCode(String body) {
        if (body == null || body.trim().isEmpty()) {
            return null;
        }
        try {
            JsonNode code = JSON.readTree(body).path("Code");
            return code.isMissingNode() || code.isNull() ? null : code.asText();
        } catch (JsonProcessingException e) {
            LOGGER.error("【通道】dysmsapi 响应体不是合法 JSON，按失败处理");
            return null;
        }
    }

    /** 指数退避；返回 false = 线程在退避中被中断 */
    private boolean sleepBackoff(int attempt) {
        try {
            Thread.sleep(retryBackoffBaseMs * (1L << (attempt - 1)));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
