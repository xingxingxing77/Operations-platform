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
 * 真短信通道（阿里云 dysmsapi）—— <b>投递已接线，缺的是凭据，不是代码</b>（10-07 批232 翻面本类的原口径「投递还没接」）。
 *
 * <p>🔴 台账口径：这枚实现是 <b>「已接线、通道未验」</b>，仍然<b>不是</b>「可发真短信」——
 * 四样凭据（accessKeyId/Secret、签名、模板码）属外部件（用户 09-25 20:3x 终裁：先不采购），所以：
 * <ul>
 *   <li>{@link #ensureUsable()} 能真实回答「配齐了吗」——凭据留空即失败（fail-loud，与
 *       {@code alipay.refund.enabled=false} 同族口径），这条<b>有</b>一手读数；</li>
 *   <li>{@link #invokeSend} 现在真调 {@code SendSms}（API 版本 {@value #API_VERSION}）：
 *       🔴 走通用包 {@code aliyun-java-sdk-core} 的 {@link CommonRequest}，⛔ 没引
 *       {@code aliyun-java-sdk-dysmsapi} 那枚专用 POJO 包（本机 {@code ~/.m2} 没有、离线拉不动），
 *       更⛔ <b>没有手写签名</b> —— 原注释那条理由仍然成立（自己给自己出一个「期望签名」＝恒真断言），
 *       签名整件事交给 SDK，本类一行密码学代码都没有。</li>
 * </ul>
 *
 * <p>🔴 <b>离线证到哪、证不到哪</b>（这条决定台账能不能被信）：参数名/动作名/版本与「{@code Code=OK} 才算提交成功」
 * 是阿里云公开 API 的形状，本机无网 ⇒ 无法现读文档核对；能离线钉死的只有「我们交给 SDK 的那份请求形状」
 * 与「非 OK 会走重试/降级」两件事（判据见 {@code AliyunSmsRequestShapeTest}）。所以这一格的实话是
 * <b>已接线未实测</b>，配好凭据后第一条验证动作写在 {@code E:\java-agent\mall-agent-web\plan\06} §10 第 4 步。
 *
 * <p>⚠️ {@code mall.sms.aliyun.template-param-key}（默认 {@code code}）是<b>唯一一处本仓无法自证的事实</b>：
 * 它是阿里云控制台建模板时定的那个变量名，模板建成什么样就得照抄什么 ⇒ 拿到凭据时**必须核对这一格**，
 * ⛔ 不许猜成"一般都用 code 吧"就当真值用。
 *
 * <p>重试与降级（06 §6「发送失败重试 3 次指数退避 → 仍失败则 warn + 计数，并让下一次请求把入口降级」）
 * 落在本类：它是随通道变的那半，服务侧不该各写一遍。
 */
@Component
@ConditionalOnProperty(name = "mall.sms.channel", havingValue = "aliyun")
public class AliyunSmsChannel implements SmsChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(AliyunSmsChannel.class);
    /** 编 `TemplateParam` 那段 JSON 与解响应里的 `Code` 用；ObjectMapper 线程安全，没必要每次新建 */
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 第 n 次退避 = base * 2^(n-1)；base 可配是为了让门禁不必真睡一秒 */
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
    /** API 版本与动作名是**接口事实**不是配置项 ⇒ 钉成常量（配错了不会报错，只会静默拿到一份看不懂的响应） */
    static final String API_VERSION = "2017-05-25";
    static final String ACTION_SEND_SMS = "SendSms";
    /** 🔴 阿里云这一支的"成功"只看 body 里的 {@code Code}，HTTP 200 不算（配额耗尽/签名不符都回 200） */
    static final String SUCCESS_CODE = "OK";
    /** SendSms 的四个入参名（公开 API 的形状；本类把它们钉进判据，改错名会当场红） */
    static final String P_PHONE = "PhoneNumbers";
    static final String P_SIGN = "SignName";
    static final String P_TEMPLATE_CODE = "TemplateCode";
    static final String P_TEMPLATE_PARAM = "TemplateParam";

    @Value("${mall.sms.aliyun.region:cn-hangzhou}")
    private String region;
    @Value("${mall.sms.aliyun.endpoint:dysmsapi.aliyuncs.com}")
    private String endpoint;
    /**
     * 模板变量名。🔴 这一格是<b>本仓唯一无法离线证实的事实</b>（阿里云控制台建模板时定的名字），
     * 默认 {@code code} 只是最常见的写法 ⇒ 拿到凭据时必须核对，⛔ 不许当"一般都用 code"就当真值用。
     */
    @Value("${mall.sms.aliyun.template-param-key:code}")
    private String templateParamKey;

    private int consecutiveFailures;

    @Override
    public String name() {
        return "aliyun";
    }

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
     * 真投递：组请求（{@link #buildRequest}）→ 打出去（{@link #execute}）→ 只认 body 里的 {@code Code}。
     * 🔴 拆成三段是为了让<b>离线钉得住的两段</b>（请求形状、非 OK 分流）各有接缝，
     *    而唯一测不了的那一段（{@code execute}）单独隔在一支里，判据一律覆盖它 ——
     *    ⛔ 不许在测不了的那段上断言任何"期望值"（那正是本类原来拒收手写签名的同一条理由）。
     */
    protected void invokeSend(String telephone, String scene, String credential) {
        String code = readCode(execute(buildRequest(telephone, credential)));
        if (!SUCCESS_CODE.equals(code)) {
            // 🔴 文案只有 Code：⛔ 不带手机号、⛔ 不带凭据 —— 这条 message 会经 send() 的 warn 落进日志，
            //    而 06 §2 的纪律是"凭据只进通道与日志"里的**通道侧**，日志里也不许出现明文
            LOGGER.error("【通道】dysmsapi 回非 OK 场景:{} Code:{}", scene, code);
            throw new IllegalStateException("dysmsapi 返回 Code=" + code);
        }
        LOGGER.info("短信已提交给 dysmsapi 场景:{}（注意：提交成功 ≠ 真机送达）", scene);
    }

    /** 包级可见是给判据的：它要逐字段看这份请求，而不是看发送结果 */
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

    /** 模板参数是**一段 JSON 文本**塞进 query ⇒ 交给 Jackson 编。⛔ 不许手拼字符串（一条 `a","x":"b` 就能改形状） */
    String templateParam(String credential) {
        try {
            return JSON.writeValueAsString(Collections.singletonMap(templateParamKey, credential));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("模板参数编不成 JSON", e);
        }
    }

    /** 🔴 唯一没有离线判据的一段：真打网络。测试一律覆盖它，真读数要等凭据（06 §10 第 4 步） */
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

    /** 读不出 Code 就回 null（⇒ 上层按失败处理）。⛔ 不把"解析不了"当成"成功"，也不把整份 body 打进日志 */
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
