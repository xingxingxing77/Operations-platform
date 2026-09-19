package com.dev.mall.portal.seckill;

import com.dev.mall.portal.seckill.dto.SeckillGoods;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Time;
import java.util.Arrays;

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
