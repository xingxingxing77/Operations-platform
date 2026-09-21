package com.dev.mall.portal.seckill;

import com.dev.mall.portal.seckill.dto.SeckillGoods;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Time;
import java.util.Arrays;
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
        assertEquals("mall-dev:seckill:order:7:26:11", keys.order(7L, 26L, 11L));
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

    @Test
    void grabScriptIsBomFreeAndDoesPassStockLimitAtomically() throws Exception {
        byte[] raw;
        try (InputStream in = getClass().getResourceAsStream("/lua/seckill-grab.lua")) {
            assertTrue(in != null, "缺少 lua/seckill-grab.lua");
            raw = in.readAllBytes();
        }
        String script = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        // BOM 会让 Redis 把首行当脚本报错，Windows 下写文件尤其容易带上
        assertFalse(Arrays.equals(Arrays.copyOf(raw, 3), new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}),
                "Lua 脚本不能带 BOM");
        assertTrue(script.contains("GETDEL"), "通行证必须一次性消费");
        assertTrue(script.contains("DECRBY"), "库存必须在脚本内扣减");
        assertTrue(script.contains("HINCRBY"), "限购必须在脚本内累加");
    }

    /**
     * 🔴 T-45 的修法闸门：跨零点场次（22:00~02:00）的**次日尾巴**必须仍算进行中。
     * 改之前 01:30 会算出「今天 22:00 开场」⇒ 判 NOT_STARTED，整段凌晨对会员不可用；
     * 当晚 23:30 那一半 B3 已修过（这里同时守住两边，别再退回「只修一半」）。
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

    /** 阳性对照：非跨零点场次（08:00~10:00）逐字不受影响 */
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
