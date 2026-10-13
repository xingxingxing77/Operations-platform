package com.dev.mall.portal.seckill;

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
 * 批336 判据④ · 秒杀余量校对的回写资格（{@link SeckillSessionService#mayRewriteStock}）。
 *
 * <p>改前 {@code reconcile} 在**开窗期间**也照写：{@code readStock} → 取 DB 的 {@code countOccupied}
 * 算 target → 裸 {@code SET}。但 Lua 的扣减发生在建单事务<b>之前</b>（{@code SeckillTradeService#grab}
 * 先抢 Redis 再 {@code place()}），在途那笔 DB 还看不见 ⇒ target 比真实余量高 ⇒ 回写等于把刚扣掉的量添回去，
 * 卖出量就超过 {@code flash_promotion_count}。收窗后不存在在途扣减，回写才安全。
 *
 * <p>口径与批53-1（T-50）一致：窗口全部<b>相对当前时刻</b>取，⛔ 不写死钟点 ——
 * 真钟进了凌晨或临近午夜，写死的夹具会红在无关的东西上。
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
