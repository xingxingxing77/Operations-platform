package com.dev.mall.portal.marketing.component;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 秒杀额度 CAS 的调用面契约：不连接 Redis，验证两件事。
 * 一是四个写入口（抢购、回补库存、补偿、钳位）都走同一把 Lua 脚本，彼此只差 delta 参数的符号；
 * 二是脚本内容里不许出现裸计数器命令（INCR/DECR）——
 * 否则会退回"抢购入口钳在额度内、回补却裸加"的形状，额度被冲破。
 */
class SeckillQuotaCasTest {

    /** 记录每次 execute 的 KEYS/ARGV，并对「脚本没有返回值」这条降级路径回 null */
    private static class Recording {
        final List<List<String>> keys = new ArrayList<>();
        final List<List<Object>> args = new ArrayList<>();
        final StringRedisTemplate template = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> scriptKeys, Object... scriptArgs) {
                keys.add(scriptKeys);
                args.add(Arrays.asList(scriptArgs));
                return null;
            }
        };
    }

    @Test
    void everyQuotaWriteGoesThroughTheSameScriptAndOnlyFlipsTheDeltaSign() {
        Recording r = new Recording();
        SeckillQuotaCas cas = new SeckillQuotaCas();

        assertEquals(SeckillQuotaCas.NO_STOCK,
                cas.grab(r.template, "stock", "pass", "bought", 1, "14", 1, 3, 900L));
        assertEquals(SeckillQuotaCas.INVALID,
                cas.replenishStock(r.template, "stock", "pass", "bought", "14", 1, 3, 900L, 1));
        assertEquals(SeckillQuotaCas.INVALID,
                cas.compensate(r.template, "stock", "pass", "bought", "14", 2, 3, 900L));
        assertNull(cas.clamp(r.template, "stock", 3, 900L),
                "脚本没返回值（键不存在/值不可解析）时钳位交 null，由 ensureStock 按 DB 差值校准");

        assertEquals(4, r.args.size());
        assertEquals(List.of("-1", "3", "14", "1", "900", "0"), r.args.get(0));
        assertEquals(List.of("1", "3", "14", "0", "900", "1"), r.args.get(1),
                "T-19 甲档：超时取消回补必须把退还件数带进同一把脚本（第 6 个参数=1），分两次写会留下「余量回来了、资格没回来」的中间态");
        assertEquals(List.of("2", "3", "14", "0", "900", "2"), r.args.get(2));
        assertEquals(List.of("0", "3", "", "0", "900", "0"), r.args.get(3));
        // 扣减与回补共用这三个键：若入口与回补各用一套键，额度钳制就对不上
        assertEquals(List.of("stock", "pass", "bought"), r.keys.get(0));
        assertEquals(r.keys.get(0), r.keys.get(1));
        assertEquals(r.keys.get(0), r.keys.get(2));
    }

    @Test
    void quotaScriptIsBomFreeAndClampsEveryWriteIntoTheQuota() throws Exception {
        byte[] raw;
        try (InputStream in = getClass().getResourceAsStream("/lua/seckill-quota-cas.lua")) {
            assertNotNull(in, "缺少 lua/seckill-quota-cas.lua");
            raw = in.readAllBytes();
        }
        String script = new String(raw, StandardCharsets.UTF_8);
        // BOM 会让 Redis 把首行当脚本报错，Windows 下写文件尤其容易带上
        assertFalse(Arrays.equals(Arrays.copyOf(raw, 3), new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}),
                "Lua 脚本不能带 BOM");
        assertTrue(script.contains("GETDEL"), "通行证必须一次性消费");
        assertTrue(script.contains("HINCRBY"), "限购必须在脚本内累加");
        // bought Hash 的两处写值（扣减与退还）都必须带 EXPIRE——只写值不续期就变成永久键
        int boughtExpireSites = script.split(
                java.util.regex.Pattern.quote("redis.call('EXPIRE', KEYS[3], ttl)"), -1).length - 1;
        assertEquals(2, boughtExpireSites, "限购 Hash 的两处写入都要续期 TTL（与 stock 键同生死）");
        assertTrue(script.contains("if clamped > cap then clamped = cap end"),
                "🔴 读到的余量必须先钳到场次量，才允许参与算术");
        assertTrue(script.contains("if after > cap then after = cap end"),
                "🔴 回补之后的值同样不得越过场次量");
        // 三条写入路径都必须经过钳位后的 SET：出现裸计数器命令就等于把洞重新打开
        assertFalse(script.contains("call('INCR"), "额度不得用裸 INCR 回补");
        assertFalse(script.contains("call('DECR"), "额度不得用裸 DECR 扣减");
        assertTrue(script.indexOf("clamped") < script.indexOf("redis.call('SET'"),
                "钳位必须先于第一次写入");
    }
}
