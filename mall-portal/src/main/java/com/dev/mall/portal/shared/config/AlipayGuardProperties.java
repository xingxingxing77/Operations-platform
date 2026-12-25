package com.dev.mall.portal.shared.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 支付宝回调校验开关。沙箱期没有 seller_id 可配时把 checkSellerId 留 false，
 * 生产必须打开并配 sellerId（实施计划 §3.3）。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "alipay.guard")
public class AlipayGuardProperties {
    private boolean checkAppId = true;
    private boolean checkSellerId = false;
    private String sellerId;
}
