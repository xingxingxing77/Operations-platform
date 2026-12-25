package com.dev.mall.portal.marketing.component;

import com.dev.mall.portal.marketing.dao.SeckillDao;
import com.dev.mall.portal.marketing.service.SeckillSessionService;
import com.dev.mall.portal.marketing.service.SeckillTradeService;

import com.dev.mall.mapper.SmsFlashPromotionMapper;
import com.dev.mall.mapper.SmsFlashPromotionSessionMapper;
import com.dev.mall.model.SmsFlashPromotion;
import com.dev.mall.model.SmsFlashPromotionSession;
import com.dev.mall.model.SmsFlashPromotionSessionExample;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.List;

/**
 * 秒杀库存兜底任务：开场前预热 + 每 5 分钟按差值校对。
 * 只做「键不存在则写入」和「count - 已占用」的校正，绝不裸重置余量。
 */
@Component
public class SeckillPreheatTask {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillPreheatTask.class);

    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private SeckillDao seckillDao;
    @Autowired
    private SmsFlashPromotionSessionMapper sessionMapper;
    @Autowired
    private SmsFlashPromotionMapper promotionMapper;
    @Autowired
    private SeckillProperties properties;
    @Autowired
    private SeckillTradeService tradeService;

    @Scheduled(fixedDelayString = "${seckill.preheat-scan-ms:60000}")
    public void preheatUpcoming() {
        SmsFlashPromotion promotion = sessionService.currentPromotion();
        if (promotion == null) {
            return;
        }
        LocalTime now = LocalTime.now();
        for (SmsFlashPromotionSession session : liveSessions()) {
            try {
                LocalTime start = LocalTime.parse(SeckillSessionService.hhmmss(session.getStartTime()));
                boolean upcoming = now.isBefore(start)
                        && !now.isBefore(start.minusMinutes(properties.getPreheatAheadMinutes()));
                if (upcoming) {
                    int adjusted = sessionService.reconcile(session.getId());
                    LOGGER.info("秒杀开场前预热 sessionId:{} 初始化/校正 {} 个商品", session.getId(), adjusted);
                }
            } catch (DateTimeParseException e) {
                LOGGER.warn("秒杀场次时间格式异常 sessionId:{}", session.getId(), e);
            }
        }
    }

    @Scheduled(fixedDelayString = "${seckill.cancel-sweep-ms:60000}")
    public void sweepUnpaidExpired() {
        for (SeckillCancelMessage message : seckillDao.selectUnpaidExpired(properties.getOrderOvertimeMs())) {
            tradeService.handleTimeoutCancel(message);
        }
    }

    @Scheduled(fixedDelayString = "${seckill.reconcile-scan-ms:300000}")
    public void reconcileActive() {
        SmsFlashPromotion promotion = sessionService.currentPromotion();
        if (promotion == null) {
            return;
        }
        for (SmsFlashPromotionSession session : liveSessions()) {
            SeckillWindow window = sessionService.window(session.getId());
            if (window != null && window.inWindow(new Date())) {
                int adjusted = sessionService.reconcile(session.getId());
                if (adjusted > 0) {
                    LOGGER.warn("秒杀库存校对产生调整 sessionId:{} 条目:{}", session.getId(), adjusted);
                }
            }
        }
    }

    private List<SmsFlashPromotionSession> liveSessions() {
        return sessionMapper.selectByExample(new SmsFlashPromotionSessionExample());
    }
}
