package com.dev.mall.portal.marketing.service;

import com.dev.mall.portal.marketing.service.SeckillSessionService;

import com.dev.mall.portal.marketing.component.SeckillWindow;

import com.dev.mall.model.SmsFlashPromotionSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 秒杀余量校对的回写资格：只有场次窗口不在进行中，才允许把 Redis 库存回写到数据库（{@link SeckillSessionService#mayRewriteStock}）。
 *
 * <p>修复前 {@code reconcile} 在开窗期间也照写：{@code readStock} 后用数据库的 {@code countOccupied}
 * 算出目标值，再直接 {@code SET}。但 Redis 扣减发生在建单事务之前
 * （{@code SeckillTradeService#grab} 先抢 Redis 再 {@code place()}），在途的订单数据库还看不见，
 * 算出的目标值就比真实余量高 —— 回写等于把刚扣掉的量添回去，卖出量会超过 {@code flash_promotion_count}。
 * 收窗后不存在在途扣减，回写才安全。
 *
 * <p>测试用的窗口全部相对当前时刻构造，不写死钟点 ——
 * 用固定钟点的话，运行到凌晨或临近午夜时，用例会因与被测逻辑无关的原因失败。
 */
class SeckillReconcileRewriteGateTest {

    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static SeckillWindow window(LocalTime start, LocalTime end) {
        SmsFlashPromotionSession session = new SmsFlashPromotionSession();
        session.setId(1L);
        return new SeckillWindow(session, start.format(HMS), end.format(HMS));
    }

    private static Date now() {
        return new Date();
    }

    private static LocalTime nowTime() {
        return LocalDateTime.ofInstant(now().toInstant(), ZoneId.systemDefault()).toLocalTime();
    }

    @Test
    @DisplayName("判据④a：场次正在窗内 ⇒ 只报不写（这一步就是超发的来源）")
    void insideWindowNeverRewrites() {
        SeckillWindow open = window(nowTime().minusMinutes(30), nowTime().plusMinutes(30));
        assertTrue(open.inWindow(now()), "夹具本身必须真在窗内，否则这条判据什么都没证");
        assertFalse(SeckillSessionService.mayRewriteStock(open, now()));
    }

    @Test
    @DisplayName("判据④b：开场前（预热那一轮）⇒ 允许回写，种子余量照常种")
    void beforeOpenMayRewrite() {
        SeckillWindow upcoming = window(nowTime().plusMinutes(1), nowTime().plusMinutes(61));
        assertFalse(upcoming.inWindow(now()), "夹具应在开场前");
        assertTrue(SeckillSessionService.mayRewriteStock(upcoming, now()));
    }

    @Test
    @DisplayName("判据④c：已收窗 ⇒ 允许回写（这时 DB 与 Redis 之间没有在途扣减）")
    void afterCloseMayRewrite() {
        SeckillWindow ended = window(nowTime().minusMinutes(61), nowTime().minusMinutes(1));
        assertFalse(ended.inWindow(now()), "夹具应在收窗后");
        assertTrue(SeckillSessionService.mayRewriteStock(ended, now()));
    }

    @Test
    @DisplayName("判据④d：开场那一秒也算在窗内（inWindow 两端闭合 ⇒ 不许回写）")
    void openingSecondIsStillInWindow() {
        LocalTime nowSecond = nowTime().withNano(0);
        SeckillWindow startingNow = window(nowSecond, nowSecond.plusMinutes(5));
        assertFalse(SeckillSessionService.mayRewriteStock(startingNow, now()));
    }

    @Test
    @DisplayName("判据④e：拿不到场次窗口时不回写（失败方向是保守的那一边）")
    void missingWindowMeansNoWrite() {
        assertFalse(SeckillSessionService.mayRewriteStock(null, now()));
    }
}
