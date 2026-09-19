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
}
