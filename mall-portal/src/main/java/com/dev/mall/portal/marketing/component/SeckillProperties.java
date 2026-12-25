package com.dev.mall.portal.marketing.component;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 秒杀运行参数，配置前缀 seckill。
 */
@Data
@Component
@ConfigurationProperties(prefix = "seckill")
public class SeckillProperties {
    /** 秒杀功能总开关。 */
    private boolean enabled = true;
    /** 秒杀通行证（pass）的有效期（秒）。 */
    private int passTtlSeconds = 60;
    /** 开场前多少分钟内允许领取通行证。 */
    private int passLeadMinutes = 10;
    /** 订单支付时限（毫秒），超时未支付由延迟消息自动取消并回补库存。 */
    private long orderOvertimeMs = 900000L;
    /** 单笔订单允许的最大购买件数。 */
    private int maxQuantityPerOrder = 1;
    /** 开场前多少分钟开始预热场次数据。 */
    private int preheatAheadMinutes = 5;
    /**
     * 订单超时取消时，是否把会员在 bought Redis Hash 中已占用的限购件数一并退还（退还后可重新购买）。
     *
     * <p>默认 true（取消即退还）。置为 false 可一键回到「本场资格已用掉、不可重买」的旧行为：
     * 超时取消仍会回补可售库存，但 bought 记录保持不变。它是退还链路异常时的降级开关。
     */
    private boolean returnQuotaOnTimeoutCancel = true;
}
