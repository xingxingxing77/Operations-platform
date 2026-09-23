package com.dev.mall.portal.seckill;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 秒杀运行参数，前缀 seckill
 */
@Data
@Component
@ConfigurationProperties(prefix = "seckill")
public class SeckillProperties {
    private boolean enabled = true;
    private int passTtlSeconds = 60;
    private int passLeadMinutes = 10;
    private long orderOvertimeMs = 900000L;
    private int maxQuantityPerOrder = 1;
    private int preheatAheadMinutes = 5;
    /**
     * 甲档（{@code T-19}）的止血开关：超时取消时是否把 {@code bought} 里的限购件数退还给会员。
     * 默认开（放开重买）；关掉即回到「本场资格已用掉」的旧口径，且**不动索引** ——
     * 它是 D42「一键降级回不放开」在实现层的落点，也是索引退不干净时（见设计稿 §4 回滚窗口）唯一能止血的东西。
     */
    private boolean returnQuotaOnTimeoutCancel = true;
}
