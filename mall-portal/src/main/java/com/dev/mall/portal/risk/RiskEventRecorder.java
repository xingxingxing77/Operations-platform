package com.dev.mall.portal.risk;

import com.dev.mall.portal.dao.RiskEventDao;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 风控事件留痕（A6.1 半 B）。命中规则（无论 block 还是 observe）都要落一行 {@code ums_risk_event}。
 *
 * <p>🔴 与 {@code pms_es_sync_fail_log} 同族：这是<b>旁账</b>，写失败不许把秒杀热路径带走
 * （该拦的照样拦），所以 catch 住只记 ERROR。代价说白：留痕写失败时会在 IT 的「命中必定留痕」
 * 那条上红，而不是在用户请求上 —— 刻意的取舍。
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

    /** 通用写入。{@code detail} 是白名单字段，⛔ 禁入请求原文与手机号。 */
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
