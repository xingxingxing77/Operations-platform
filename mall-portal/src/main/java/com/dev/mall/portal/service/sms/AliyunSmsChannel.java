package com.dev.mall.portal.service.sms;

import com.dev.mall.common.exception.Asserts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 真短信通道（阿里云 dysmsapi）—— <b>本批只到「凭据门 + 重试/降级形状」，投递本身还没接</b>。
 *
 * <p>🔴 台账口径：这枚实现是 <b>「已实现未开启」</b>，不是「可发真短信」。三样凭据（accessKeyId/Secret、
 * 签名、模板码）属外部件（用户 09-25 20:3x 终裁：先不采购），所以：
 * <ul>
 *   <li>{@link #ensureUsable()} 已经能真实回答「配齐了吗」——凭据留空即失败（fail-loud，与
 *       {@code alipay.refund.enabled=false} 同族口径），这条<b>有</b>一手读数；</li>
 *   <li>{@link #invokeSend} 里的投递是<b>占位</b>：本仓 {@code ~/.m2} 没有 dysmsapi SDK（现证：只有
 *       oss/ecs/kms/ram/sts/core），而离线仓也拉不进新依赖，手写签名又没有任何可信测试向量可以钉
 *       （自己给自己出一个「期望值」＝恒真断言）⇒ 宁可不写，也不交一份看着像实现的签名代码。
 *       第 4 步拿到凭据时替换这一个方法即可，外面那圈重试/降级已经落好并可测。</li>
 * </ul>
 *
 * <p>重试与降级（06 §6「发送失败重试 3 次指数退避 → 仍失败则 warn + 计数，并让下一次请求把入口降级」）
 * 落在本类：它是随通道变的那半，服务侧不该各写一遍。
 */
@Component
@ConditionalOnProperty(name = "mall.sms.channel", havingValue = "aliyun")
public class AliyunSmsChannel implements SmsChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(AliyunSmsChannel.class);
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
     * 真正的 API 调用。<b>占位</b>：接入 dysmsapi 后替换本方法体（发送参数就是下面断言里那四样凭据 +
     * {@code PhoneNumbers}/{@code TemplateParam}），重试与降级不用动。
     */
    protected void invokeSend(String telephone, String scene, String credential) {
        throw new IllegalStateException("aliyun 短信通道尚未接入 SDK（dysmsapi），配好凭据后按 06 §10 第 4 步落地投递");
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
