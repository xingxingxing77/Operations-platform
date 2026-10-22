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
 * 本地短信通道：把验证码凭据写进日志，替代历史上"凭据打进 HTTP 响应体"的做法。
 * 开发取码走控制台：{@code event=sms_send ... credential=xxxxxx}。
 *
 * <p>它不发短信，也不假装发过：每次只记一条 {@code warn} 日志，并把投递留在进程内（{@link #lastCredential}）。
 * 因此经它发出的凭据只能证明发送链路代码正确，不能证明短信真实送达。
 *
 * <p>装配条件：只在 {@code mall.sms.channel=logging} 时存在；默认 {@code application.yml} 是 {@code disabled}，
 * 只有 {@code application-dev.yml} 改成 logging，prod/compose 环境拿不到这个 bean。
 * 契约原文写的是"仅 dev profile 可装配"，这里用属性而不是 {@code @Profile} 把关：与退款桩
 * {@code LocalStubRefundChannel} 一致，且集成测试用 {@code @ActiveProfiles("it")} 装配时拿不到 dev profile 的 bean。
 */
@Component
@ConditionalOnProperty(name = "mall.sms.channel", havingValue = "logging")
public class LoggingSmsChannel implements SmsChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingSmsChannel.class);
    /** 进程内只保留最近这么多条：这是联调辅助，不是消息存储，不能让它无界增长 */
    private static final int RECENT_LIMIT = 50;

    private final Deque<String[]> recent = new ArrayDeque<>();

    @Override
    public String name() {
        return "logging";
    }

    @Override
    public void ensureUsable() {
        // 本地通道永远可用：它的职责就是在本地替真通道把发送链路完整跑通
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
     * 清空进程内记录。测试用：取码之前先清一次，之后读到的就必然是这一次投递的凭据 ——
     * 否则"请求被频控挡下、根本没投递"时会读到上一次的残留码，断言就变成假通过。
     * 生产不需要它（记录只是联调辅助，容量已经封顶）。
     */
    public synchronized void forget() {
        recent.clear();
    }

    /**
     * 最近一次投递给某场景的凭据；没有则 {@code null}。
     * 供本地联调与测试取用：要断言"凭据到达了通道、且没进响应体"，只能从通道这一侧取，
     * 不能从 HTTP 响应里搜索（凭据进响应体正是本类要消灭的做法）。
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
