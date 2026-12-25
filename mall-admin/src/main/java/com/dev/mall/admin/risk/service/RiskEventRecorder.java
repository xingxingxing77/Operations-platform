package com.dev.mall.admin.risk.service;

import com.dev.mall.admin.risk.dao.RiskEventDao;
import com.dev.mall.admin.risk.dto.RiskEvent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 风控事件留痕：所有「拒绝」动作都要落一条记录，否则无从审计。
 *
 * <p>与 {@code pms_es_sync_fail_log} 一样属于旁路记录表：写入失败不许拖垮业务线程
 * （该拒绝的请求照常拒绝），所以这里 catch 住只记 ERROR。
 * 代价是写库失败时这条拒绝不会留痕，缺口只体现在记录侧、不影响用户请求——刻意的取舍，不是遗漏。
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
     * 记一条 AI 查询被闸门拒的事件。
     *
     * @param gate   被哪一道闸门拒绝（1/2/3/4）
     * @param reason 拒绝原因（调用方保证不含原始输入）
     * @param view   被请求的视图名（可空）
     */
    public void recordAiQueryRejected(int gate, String reason, String view) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("gate", gate);
        detail.put("reason", reason);
        detail.put("view", view);
        record("ai_text2sql", "mall-ai", gate == 2 ? 1 : 0, "block", detail);
    }

    /**
     * 记一条事件。
     *
     * @param detail 会被序列化成 JSON；只放白名单字段，禁止放入原始输入与手机号
     */
    public void record(String eventType, String source, int riskLevel, String action, Map<String, Object> detail) {
        try {
            RiskEvent event = new RiskEvent();
            event.setEventType(eventType);
            event.setSource(source);
            event.setRiskLevel(riskLevel);
            event.setAction(action);
            event.setDetail(objectMapper.writeValueAsString(detail));
            riskEventDao.insert(event);
        } catch (Exception e) {
            log.error("风控事件留痕失败 eventType={} source={} action={}", eventType, source, action, e);
        }
    }
}
