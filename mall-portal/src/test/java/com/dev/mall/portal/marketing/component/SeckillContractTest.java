package com.dev.mall.portal.marketing.component;

import com.dev.mall.portal.marketing.service.SeckillSessionService;

import com.dev.mall.portal.marketing.component.SeckillWindow;

import com.dev.mall.portal.marketing.dto.SeckillGoods;
import com.dev.mall.portal.marketing.dto.SeckillGrabResult;
import com.dev.mall.portal.marketing.dto.SeckillPassResult;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.sql.Time;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 秒杀契约单测：不需要任何中间件，随 mvn test 默认可跑
 */
class SeckillContractTest {

    @Test
    void keysCarryTheCacheNamespace() {
        SeckillKeys keys = new SeckillKeys();
        ReflectionTestUtils.setField(keys, "namespace", "mall-dev");
        assertEquals("mall-dev:seckill:stock:7:26", keys.stock(7L, 26L));
        assertEquals("mall-dev:seckill:pass:7:26:11", keys.pass(7L, 26L, 11L));
        assertEquals("mall-dev:seckill:bought:7:26", keys.bought(7L, 26L));
    }

    @Test
    void formatsSqlTimeColumnsAsClockStrings() {
        // MBG 把 TIME 列映射成 java.sql.Time，它的 toInstant 会抛异常，必须走格式化
        assertEquals("20:00:00", SeckillSessionService.hhmmss(Time.valueOf("20:00:00")));
        assertEquals("08:00:00", SeckillSessionService.hhmmss(Time.valueOf("08:00:00")));
    }

    @Test
    void relationWithoutPriceStockOrLimitNeverEntersTheChain() {
        SeckillGoods goods = sellableGoods();
        goods.setFlashPromotionPrice(null);
        assertFalse(SeckillSessionService.isSellable(goods));

        goods = sellableGoods();
        goods.setFlashPromotionCount(0);
        assertFalse(SeckillSessionService.isSellable(goods));

        goods = sellableGoods();
        goods.setFlashPromotionLimit(null);
        assertFalse(SeckillSessionService.isSellable(goods));

        assertTrue(SeckillSessionService.isSellable(sellableGoods()));
    }

    /**
     * 跨零点场次（22:00~02:00）的次日凌晨段必须仍算进行中。
     * 曾经的缺陷：01:30 会被算成「今天 22:00 开场」⇒ 判 NOT_STARTED，整段凌晨对会员不可用。
     * 次日凌晨与当晚（23:30）两侧都要覆盖，防止退回「只修一半」的状态。
     */
    @Test
    void crossMidnightTailStaysInProgress() {
        SeckillWindow crossing = window("22:00:00", "02:00:00");
        assertEquals("IN_PROGRESS", crossing.statusAt(at(22, 0)), "开场整点inclusive");
        assertEquals("IN_PROGRESS", crossing.statusAt(at(23, 30)), "当晚（B3 已修的那半）");
        assertEquals("IN_PROGRESS", crossing.statusAt(at(0, 0)), "零点整");
        assertEquals("IN_PROGRESS", crossing.statusAt(at(1, 30)), "🔴 次日凌晨（本轮修的这半）");
        assertEquals("IN_PROGRESS", crossing.statusAt(at(2, 0)), "结束时刻inclusive");
        assertTrue(crossing.inWindow(at(1, 30)));
        assertFalse(crossing.inWindow(at(2, 1)), "过了次日结束点就不再在这场内");
        assertFalse(crossing.inWindow(at(12, 0)), "白天属于「今晚还没开场」");
        assertEquals("NOT_STARTED", crossing.statusAt(at(12, 0)));
    }

    /** 次日凌晨算出的 secondsToEnd 必须是「离本场结束还有多久」，不能是绕到明天的巨大值（键 TTL 直接吃这个数） */
    @Test
    void secondsToEndInsideTheTailIsTheRealRemaining() {
        SeckillWindow crossing = window("22:00:00", "02:00:00");
        assertEquals(1800L, crossing.secondsToEnd(at(1, 30)), "01:30 距 02:00 是 30 分钟");
        assertEquals(3600L, crossing.secondsToEnd(at(1, 0)));
        assertTrue(crossing.startAt(at(1, 30)).toLocalDate()
                .equals(at(1, 30).toInstant().atZone(java.time.ZoneId.systemDefault()).toLocalDate().minusDays(1)),
                "次日尾巴的开场时刻必须回退到前一天");
    }

    /** 正向对照：非跨零点的普通场次（08:00~10:00）判定逐点不变，确认跨零点修复没有波及正常路径 */
    @Test
    void plainWindowJudgementIsUnchanged() {
        SeckillWindow plain = window("08:00:00", "10:00:00");
        assertEquals("NOT_STARTED", plain.statusAt(at(7, 59)));
        assertEquals("IN_PROGRESS", plain.statusAt(at(8, 0)));
        assertEquals("IN_PROGRESS", plain.statusAt(at(9, 30)));
        assertEquals("ENDED", plain.statusAt(at(10, 1)));
        assertEquals(600L, plain.secondsToEnd(at(9, 50)));
        // 退化配置（end == start）走原路径，不回退一天
        SeckillWindow degenerate = window("00:00:00", "00:00:00");
        assertTrue(degenerate.startAt(at(0, 0)).toLocalTime().getHour() == 0);
    }

    /**
     * 通行证语义的契约（历史缺陷：pass 值从未被校验，最终处置是「取消回显值」而不是补校验）。
     * 这条测试防回潮：只要有人把 {@code pass} 类字段加回 {@link SeckillPassResult}，
     * 服务端就又在外发一个「客户端拿去才能用」的凭据，而 Lua 侧只做 {@code EXISTS + GETDEL}、根本不校验它——
     * 那等于把一次性资格降级成可转发、可留存的令牌。所以断言的是「响应 DTO 里不存在凭据形态的字段」。
     * 另用 {@link SeckillGrabResult} 做正向对照：它的 {@code orderId}/{@code orderSn} 是真要回显给前端的业务字段，
     * 同一套反射取字段必须能看到它们——否则上面那条断言只是反射过滤写错导致的恒真（怎么跑都通过）。
     */
    @Test
    void passResultCarriesNoCredentialToForward() {
        var passFields = declaredNonSyntheticFields(SeckillPassResult.class);
        assertEquals(java.util.Set.of("expireSeconds", "message"), passFields,
                "通行证结果只回显倒计时与文案，T-21 的处置就是「取消回显值」");
        assertTrue(passFields.stream().noneMatch(n -> n.toLowerCase().matches(".*(pass|token|ticket|secret|credential).*")),
                "不能出现凭据形态的字段名，实测字段=" + passFields);

        var grabFields = declaredNonSyntheticFields(SeckillGrabResult.class);
        assertTrue(grabFields.containsAll(java.util.Set.of("orderId", "orderSn")),
                "阳性对照：抢购结果确实在回显订单号，说明上面那条反射判据不是恒真");
    }

    /** 去掉编译期/插桩期注入的字段（{@code $jacocoData}、内部类的 {@code this$0}），只留业务声明字段 */
    private java.util.Set<String> declaredNonSyntheticFields(Class<?> type) {
        return java.util.Arrays.stream(type.getDeclaredFields())
                .map(java.lang.reflect.Field::getName)
                .filter(n -> !n.startsWith("$") && !n.startsWith("this$"))
                .collect(java.util.stream.Collectors.toSet());
    }

    private SeckillWindow window(String startHms, String endHms) {
        com.dev.mall.model.SmsFlashPromotionSession session = new com.dev.mall.model.SmsFlashPromotionSession();
        session.setId(7L);
        session.setName("contract-window");
        session.setStartTime(Time.valueOf(startHms));
        session.setEndTime(Time.valueOf(endHms));
        session.setStatus(1);
        return new SeckillWindow(session, startHms, endHms);
    }

    /** 今天（基准日）的 HH:mm 时刻；跨零点判定只依赖时分与「今天是哪天」的关系 */
    private Date at(int hour, int minute) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour);
        cal.set(java.util.Calendar.MINUTE, minute);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTime();
    }

    private SeckillGoods sellableGoods() {
        SeckillGoods goods = new SeckillGoods();
        goods.setSeckillGoodsId(42L);
        goods.setSessionId(7L);
        goods.setProductId(26L);
        goods.setFlashPromotionPrice(new BigDecimal("3293.10"));
        goods.setFlashPromotionCount(100);
        goods.setFlashPromotionLimit(1);
        return goods;
    }
}
