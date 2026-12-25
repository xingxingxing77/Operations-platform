package com.dev.mall.portal.ops.risk;

import com.dev.mall.portal.ops.dao.RiskEventDao;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 风控事件留痕：命中规则的请求（无论 block 还是 observe）都要写一行 {@code ums_risk_event}。
 *
 * <p>与 {@code pms_es_sync_fail_log} 同属旁路记录：留痕写失败不许拖垮秒杀热路径（该拦的照样拦），
 * 所以 catch 住只记 ERROR。代价是留痕写失败时只体现为日志里的 ERROR，用户请求不受影响 ——
 * 刻意的取舍。
 */
@Component
public class RiskEventRecorder {

    private static final Logger log = LoggerFactory.getLogger(RiskEventRecorder.class);

    private final RiskEventDao riskEventDao;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public RiskEventRecorder(RiskEventDao riskEventDao) {
        this.riskEventDao = riskEventDao;
    }

    /**
     * 记一条秒杀风控事件。
     *
     * @param verdict 规则引擎的裁决；未命中时静默返回（避免调用方还要自己判一遍）
     */
    public void recordSeckill(Long memberId, Long productId, RiskRuleEngine.Verdict verdict) {
        if (verdict == null || !verdict.hit()) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rule", verdict.getRuleCode());
        detail.put("reason", verdict.getReason());
        detail.put("productId", productId);
        write("seckill", memberId, productId, "portal", verdict.getRiskLevel(), verdict.getAction(), detail);
    }

    /** 通用写入。{@code detail} 只放白名单字段，禁止写入请求原文与手机号。 */
    public void write(String eventType, Long memberId, Long productId, String source,
                      int riskLevel, String action, Map<String, Object> detail) {
        try {
            riskEventDao.insert(eventType, memberId, null, productId, source, riskLevel, action,
                    objectMapper.writeValueAsString(detail));
        } catch (Exception e) {
            log.error("风控事件留痕失败 eventType={} source={} action={}", eventType, source, action, e);
        }
    }
}
