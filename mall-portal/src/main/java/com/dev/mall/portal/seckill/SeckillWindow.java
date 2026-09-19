package com.dev.mall.portal.seckill;

import com.dev.mall.model.SmsFlashPromotionSession;
import lombok.Getter;

import java.time.LocalTime;
import java.util.Date;

/**
 * 场次时间窗（按 HH:mm:ss 字符串判定，避开 java.sql.Time 的时区陷阱）
 */
@Getter
public class SeckillWindow {
    private final SmsFlashPromotionSession session;
    private final String startHms;
    private final String endHms;

    SeckillWindow(SmsFlashPromotionSession session, String startHms, String endHms) {
        this.session = session;
        this.startHms = startHms;
        this.endHms = endHms;
    }

    public Long sessionId() {
        return session.getId();
    }

    public String hms(Date date) {
        return SeckillSessionService.hhmmss(date);
    }

    public boolean inWindow(Date now) {
        String current = hms(now);
        return startHms.compareTo(current) <= 0 && current.compareTo(endHms) <= 0;
    }

    /**
     * 开始前 leadMinutes 分钟内允许领取通行证
     */
    public boolean inLeadWindow(Date now, int leadMinutes) {
        String current = hms(now);
        return LocalTime.parse(startHms).minusMinutes(leadMinutes).toString().compareTo(current) <= 0
                && current.compareTo(startHms) <= 0;
    }
}
