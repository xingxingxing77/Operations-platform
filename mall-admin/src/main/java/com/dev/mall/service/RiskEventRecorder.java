package com.dev.mall.service;

import com.dev.mall.dao.RiskEventDao;
import com.dev.mall.dto.RiskEvent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 风控事件留痕（A6.1）。所有「拒绝」都要留下一行 —— 不然审计面无从谈起。
 *
 * <p>🔴 与 {@code pms_es_sync_fail_log} 同族：这是<b>旁账</b>，写失败不许把业务线程带走
 * （拒绝该拒的还是拒），所以这里 catch 住只记 ERROR。代价说白：写失败时「拒绝必定留痕」这条判据
 * 会红在 IT 上，而不是在用户请求上 —— 这是刻意的取舍，不是漏了。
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
     * @param gate   被第几道拒（1/2/3/4）
     * @param reason 拒绝原因（⛔ 调用方保证不含原始输入）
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
     * @param detail 会被序列化成 JSON；🔴 <b>白名单字段</b>，⛔ 禁入原始输入与手机号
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
