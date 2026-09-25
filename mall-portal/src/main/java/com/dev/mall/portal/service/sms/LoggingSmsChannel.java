package com.dev.mall.portal.service.sms;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 本地通道 —— <b>把凭据打进日志，替掉「打进 HTTP 响应」那个形状</b>（06 §6 对 {@code auth-code-echo} 的处置）。
 * 开发取码从此走控制台：{@code event=sms_send ... credential=xxxxxx}。
 *
 * <p>🔴 它<b>不发短信</b>，也不假装发过：每次记一条 {@code warn} 并把投递留在进程内（{@link #lastCredential}），
 * 所以读数一律要标「<b>通道未验</b>」——它证明的是我方代码形状，不是「短信送达」。
 *
 * <p>装配门：只在 {@code mall.sms.channel=logging} 时存在，而基线 {@code application.yml} 是 {@code disabled}
 * ⇒ 只有 {@code application-dev.yml} 会改成 logging，prod/compose 拿不到这枚 bean。
 * ⚪ 契约原文写的是「仅 dev profile 可装配」，本仓用<b>属性</b>而不是 {@code @Profile} 把关：与退款桩
 * {@code LocalStubRefundChannel} 同一个口径，且 IT 需要装配它来出判据（{@code @ActiveProfiles("it")} 拿不到 dev profile 的 bean）。
 */
@Component
@ConditionalOnProperty(name = "mall.sms.channel", havingValue = "logging")
public class LoggingSmsChannel implements SmsChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingSmsChannel.class);
    /** 进程内只留最近这么多条：这是个联调口子，不是消息存储，不能让它无界涨 */
    private static final int RECENT_LIMIT = 50;

    private final Deque<String[]> recent = new ArrayDeque<>();

    @Override
    public String name() {
        return "logging";
    }

    @Override
    public void ensureUsable() {
        // 本地通道永远可用：这正是要它替真通道把链路跑到能看形状的原因
    }

    @Override
    public synchronized void send(String telephone, String scene, String credential) {
        LOGGER.warn("【通道未验】logging 短信通道生效，凭据只进日志不进响应体 telephone={} scene={} credential={}",
                telephone, scene, credential);
        recent.addLast(new String[]{scene, credential});
        while (recent.size() > RECENT_LIMIT) {
            recent.removeFirst();
        }
    }

    /**
     * 清空记性。<b>给判据用</b>：取码之前先清一次，之后读到的就必然是<b>这一次</b>投递的凭据 ——
     * 否则「请求被频控挡下、根本没投递」会读到上一台的残留码，判据就变成假绿。
     * ⚪ 生产不需要它（记性只是联调口子，容量已经封顶）。
     */
    public synchronized void forget() {
        recent.clear();
    }

    /**
     * 最近一次投递给某场景的凭据；没有则 {@code null}。
     * 给本地联调（控制台之外的手抄替身）与判据用 —— 判据要断「凭据到了通道、且没进响应体」，
     * 只能从通道这一侧取，不能从 HTTP 响应里 grep（那正是本类要消灭的形状）。
     */
    public synchronized String lastCredential(String scene) {
        List<String[]> snapshot = new ArrayList<>(recent);
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (snapshot.get(i)[0].equals(scene)) {
                return snapshot.get(i)[1];
            }
        }
        return null;
    }
}
