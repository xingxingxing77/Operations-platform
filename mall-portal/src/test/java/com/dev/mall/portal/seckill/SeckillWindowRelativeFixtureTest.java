package com.dev.mall.portal.seckill;

import com.dev.mall.model.SmsFlashPromotionSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批53-1（T-50）：把 {@code SeckillConcurrencyIT.windowGate} 那套「相对当前时刻取窗口」的规则
 * 在**任意钟点**上钉死 —— 它不依赖容器、不依赖真钟，因此 23:5x 那个假红在这里根本藏不住。
 *
 * 🔴 为什么要单独测这套规则：场次表那两列是 {@code TIME}、**没有日期**
 * （{@code document/sql/mall.sql:2002-2003}「每日开始/结束时间」），所以「未来场」只在
 * {@code now} 还没到当天末尾时才表达得出来。旧夹具写死 23:50:00~23:59:59，真钟一进那 10 分钟
 * 就被 {@link SeckillWindow#statusAt} 判成 IN_PROGRESS ⇒ 红的是别的东西（SaTokenContext），
 * 与真实缺陷无关。规则本身正确与否，必须能用假时刻证明。
 */
class SeckillWindowRelativeFixtureTest {

    /**
     * 与 IT 夹具同一套规则：未来窗 = [now+60s, 23:59:59]，已收窗 = [00:00:00, now-15s]。
     * 🔴 可表达性判的是**回绕**，不是"距午夜还留多少保守量"：{@code LocalTime} 的加减会绕过零点，
     * 一旦绕回去，算出来的钟点看着"合法"却落在错误的那天 —— 而 TIME 列没有日期可以承载它。
     * 未绕回的充要条件就是"加完更晚 / 减完更早"，这条同时是**可观察**的（把它写松，判据会红）。
     */
    private static LocalTime futureStart(LocalTime now) {
        return now.plusSeconds(60);
    }

    private static LocalTime pastEnd(LocalTime now) {
        return now.minusSeconds(15);
    }

    private static boolean futureExpressible(LocalTime now) {
        return futureStart(now).isAfter(now);
    }

    private static boolean pastExpressible(LocalTime now) {
        return pastEnd(now).isBefore(now);
    }

    private static SeckillWindow window(String startHms, String endHms) {
        SmsFlashPromotionSession session = new SmsFlashPromotionSession();
        session.setId(990_001L);
        return new SeckillWindow(session, startHms, endHms);
    }

    private static Date at(LocalTime time) {
        return Date.from(LocalDateTime.of(LocalDate.of(2026, 1, 15), time)
                .atZone(ZoneId.systemDefault()).toInstant());
    }

    @Test
    @DisplayName("规则在任意钟点都成立：未来窗判 NOT_STARTED、已收窗判 ENDED（旧夹具的 23:55 也在样本里）")
    void relativeWindowsHoldAtEveryClockSample() {
        LocalTime[] samples = {
                LocalTime.of(0, 0, 16),   // 刚过已收窗的可表达下界
                LocalTime.of(0, 5, 0),
                LocalTime.of(3, 0, 0),    // 本批实跑时段附近
                LocalTime.of(12, 0, 0),
                LocalTime.of(22, 30, 0),
                LocalTime.of(23, 55, 0),  // 🔴 旧夹具在这里必假红（它就落在 23:50~23:59:59 内）
                LocalTime.of(23, 58, 59)  // 未来窗可表达的最晚一秒（+60s = 23:59:59，不退绕）
        };
        for (LocalTime now : samples) {
            assertTrue(futureExpressible(now), "未来窗应可表达 @ " + now);
            assertTrue(pastExpressible(now), "已收窗应可表达 @ " + now);

            assertEquals("NOT_STARTED", window(hms(futureStart(now)), "23:59:59").statusAt(at(now)),
                    "开场时刻 " + futureStart(now) + " 在 " + now + " 之后 ⇒ 必须判未开始");
            assertEquals("ENDED", window("00:00:00", hms(pastEnd(now))).statusAt(at(now)),
                    "收场时刻 " + pastEnd(now) + " 在 " + now + " 之前 ⇒ 必须判已收");
        }
    }

    @Test
    @DisplayName("TIME 列的表达能力边界：23:59 之后发不出未来窗、00:00:15 之前发不出已收窗，夹具必须认下来")
    void boundaryRefusesWhatTheTimeColumnsCannotExpress() {
        // 这两段是本批**故意**留下的：宁可前置断言当场报「换时刻重跑」，也不要拿一个已开场的场去断 NOT_STARTED。
        // 边界由"有没有绕回零点"决定，不是拍一个保守提前量 —— 写成提前量那一支就不可观察（变异会存活）。
        assertFalse(futureExpressible(LocalTime.of(23, 59, 0)), "23:59:00 + 60s 绕回 00:00:00，TIME 列没有日期可承载");
        assertFalse(futureExpressible(LocalTime.of(23, 59, 30)));
        assertFalse(pastExpressible(LocalTime.of(0, 0, 10)), "00:00:10 - 15s 绕回前一天 23:59:55");
        assertFalse(pastExpressible(LocalTime.MIDNIGHT));

        // 两侧各自最晚/最早的可表达一秒，判定仍正确（防的是「边界写太紧把自己挡死」）
        assertTrue(futureExpressible(LocalTime.of(23, 58, 59)));
        assertEquals("NOT_STARTED", window("23:59:59", "23:59:59").statusAt(at(LocalTime.of(23, 58, 59))));
        assertTrue(pastExpressible(LocalTime.of(0, 0, 16)));
        assertEquals("ENDED", window("00:00:00", "00:00:01").statusAt(at(LocalTime.of(0, 0, 16))));
    }

    @Test
    @DisplayName("旧夹具那个写死的 23:50~23:59:59 窗口，在 23:55 确实判 IN_PROGRESS（T-50 的根，钉住别退回写死钟点）")
    void hardcodedLateNightWindowWouldBeInProgressAtThatClock() {
        SeckillWindow oldFixture = window("23:50:00", "23:59:59");
        assertEquals("IN_PROGRESS", oldFixture.statusAt(at(LocalTime.of(23, 55, 0))),
                "这就是旧夹具假红的机制：窗口正在进行，断言却要 NOT_STARTED");
        assertEquals("NOT_STARTED", oldFixture.statusAt(at(LocalTime.of(23, 49, 59))),
                "同一条夹具只有 23:50 之前才碰巧成立 ⇒ 它测的其实是钟点，不是门禁");
    }

    private static String hms(LocalTime time) {
        return String.format("%02d:%02d:%02d", time.getHour(), time.getMinute(), time.getSecond());
    }
}
