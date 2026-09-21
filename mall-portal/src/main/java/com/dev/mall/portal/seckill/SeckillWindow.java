package com.dev.mall.portal.seckill;

import com.dev.mall.model.SmsFlashPromotionSession;
import lombok.Getter;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Date;

/**
 * 场次时间窗。
 * 早期版本按 HH:mm:ss 字符串直接比较，跨零点的场次（如 23:30~00:30）会算出
 * 「start &gt; end」而永远判成未开始，库存键 TTL 也会算成负数被夹到 60 秒；
 * 现在统一折算成绝对时间：结束时刻不晚于开场时刻就记到次日。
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

    /**
     * 开场时刻。场次只带 HH:mm:ss、没有日期，所以日期取自被判断的那个时刻。
     *
     * 🔴 跨零点场次（{@code end < start}，如 22:00~02:00）的「次日尾巴」——{@code now} 的时分落在 {@code [00:00, end]} 内——
     * 属于**前一天开的那一场**，所以开场时刻要回退一天；否则 01:30 会算出「今天 22:00 开场」而判成未开始，
     * 整段凌晨可售卖时间对会员不可用（领证与抢单都被门禁挡掉）。这条规则就是缺陷 T-45 的修法。
     * 非跨零点场次（含 {@code end == start} 的退化配置）行为逐字不变。
     */
    public LocalDateTime startAt(Date now) {
        LocalDateTime current = toLocalDateTime(now);
        LocalTime start = LocalTime.parse(startHms);
        LocalTime end = LocalTime.parse(endHms);
        if (end.isBefore(start) && !current.toLocalTime().isAfter(end)) {
            return current.toLocalDate().minusDays(1).atTime(start);
        }
        return current.toLocalDate().atTime(start);
    }

    /**
     * 结束时刻；跨零点（end &lt;= start）时记到次日
     */
    public LocalDateTime endAt(Date now) {
        LocalDateTime start = startAt(now);
        LocalDateTime end = start.toLocalDate().atTime(LocalTime.parse(endHms));
        return end.isBefore(start) ? end.plusDays(1) : end;
    }

    public boolean inWindow(Date now) {
        LocalDateTime current = toLocalDateTime(now);
        return !current.isBefore(startAt(now)) && !current.isAfter(endAt(now));
    }

    /**
     * 开始前 leadMinutes 分钟内允许领取通行证。
     * 用 LocalDateTime 做减法，凌晨开场的场（如 00:05 开场、提前 10 分钟）会自然落到「前一天 23:55」，
     * 不会再出现字符串/LocalTime 减法回绕导致的判否
     */
    public boolean inLeadWindow(Date now, int leadMinutes) {
        LocalDateTime start = startAt(now);
        return within(toLocalDateTime(now), start.minusMinutes(leadMinutes), start);
    }

    /**
     * 距结束还剩多少秒（跨零点为正）
     */
    public long secondsToEnd(Date now) {
        return Duration.between(toLocalDateTime(now), endAt(now)).getSeconds();
    }

    /**
     * NOT_STARTED / IN_PROGRESS / ENDED —— 全仓唯一一份场次状态判定
     */
    public String statusAt(Date now) {
        LocalDateTime current = toLocalDateTime(now);
        if (current.isBefore(startAt(now))) {
            return "NOT_STARTED";
        }
        return current.isAfter(endAt(now)) ? "ENDED" : "IN_PROGRESS";
    }

    private static boolean within(LocalDateTime value, LocalDateTime from, LocalDateTime to) {
        return !value.isBefore(from) && !value.isAfter(to);
    }

    private static LocalDateTime toLocalDateTime(Date date) {
        return LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }
}
