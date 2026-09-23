package com.dev.mall.portal.seckill;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 秒杀活动额度的唯一写入口（{@code lua/seckill-quota-cas.lua}）。
 * 入口扣减、超时取消回补、DB 回滚补偿、读侧钳位共用同一把脚本，为的是守住一条不变式：
 * <b>任何一次写入之后，Redis 余量都落在 [0, 场次量] 之内</b>。
 * 回补与扣减若各写一套语义（原先 Java 侧的 {@code increment}），外部把键写成大数就能绕过场次量建单，
 * 键过期后裸 {@code INCR} 还会造出没有上限、没有 TTL 的永久键。
 */
@Component
public class SeckillQuotaCas {

    public static final long OK = 1L;
    public static final long NO_STOCK = -1L;
    public static final long NO_PASS = -2L;
    public static final long OVER_LIMIT = -3L;
    public static final long KEY_MISSING = -4L;
    public static final long INVALID = -5L;

    private final RedisScript<Long> script;

    public SeckillQuotaCas() {
        DefaultRedisScript<Long> redisScript = new DefaultRedisScript<>();
        redisScript.setLocation(new ClassPathResource("lua/seckill-quota-cas.lua"));
        redisScript.setResultType(Long.class);
        try {
            redisScript.afterPropertiesSet();
        } catch (Exception e) {
            throw new IllegalStateException("秒杀额度 CAS 脚本加载失败", e);
        }
        this.script = redisScript;
    }

    /**
     * 单次原子完成「通行证 → 额度 → 限购」的扣减，并把结果钳在 [0, cap] 内。
     * 时间窗与参数合法性由 Java 侧先判（省一次 Redis 往返），不进脚本。
     */
    public long grab(StringRedisTemplate redis, String stockKey, String passKey, String boughtKey,
                     int quantity, String memberId, int limit, int cap, long ttlSeconds) {
        return execute(redis, List.of(stockKey, passKey, boughtKey), NO_STOCK,
                String.valueOf(-quantity), String.valueOf(cap), memberId, String.valueOf(limit),
                String.valueOf(ttlSeconds), "0");
    }

    /**
     * 超时取消消费端的额度回补：与扣减同一把 CAS，所以「回补后再抢」与「抢完再回补」共用同一个上限，
     * 不会把键凭空写成没有上限、没有 TTL 的形态。
     * <p>
     * {@code boughtUndo} = 同一次原子写里退还的限购件数（{@code T-19} 甲档：超时取消要让会员能重买）。
     * 必须是同一个 Lua 调用 —— 分两次写会出现「余量回来了但资格没回来」的中间态，那个洞就是甲档要堵的东西。
     * 幂等由调用方闸门保证（{@code markCancelled} 的 0 行 ⇒ 同一单不会退第二次）；
     * 脚本侧另有兜底：退还量不超过 Hash 里已有的计数。
     */
    public long replenishStock(StringRedisTemplate redis, String stockKey, String passKey, String boughtKey,
                               String memberId, int quantity, int cap, long ttlSeconds, int boughtUndo) {
        return execute(redis, List.of(stockKey, passKey, boughtKey), INVALID,
                String.valueOf(quantity), String.valueOf(cap), memberId, "0",
                String.valueOf(ttlSeconds), String.valueOf(boughtUndo));
    }

    /**
     * DB 事务回滚后的补偿：额度回补 + 同一次原子写里退还限购件数（通行证不恢复，由用户重新领取）。
     */
    public long compensate(StringRedisTemplate redis, String stockKey, String passKey, String boughtKey,
                           String memberId, int quantity, int cap, long ttlSeconds) {
        return execute(redis, List.of(stockKey, passKey, boughtKey), INVALID,
                String.valueOf(quantity), String.valueOf(cap), memberId, "0",
                String.valueOf(ttlSeconds), String.valueOf(quantity));
    }

    /**
     * 读侧钳位：把 &gt; 场次量的值压回真值；值合法但 TTL 丢了（被外部裸 {@code SET} 过）也补写一次把 TTL 带回。
     * 两种情况都不写：值合法且带 TTL —— 那等于每次读会场都在续命额度键。
     *
     * @return 钳位之后的余量；null 表示键不存在或值不可解析，调用方需按 DB 差值校准
     */
    public Integer clamp(StringRedisTemplate redis, String stockKey, int cap, long ttlSeconds) {
        Long result = execute(redis, List.of(stockKey), KEY_MISSING,
                "0", String.valueOf(cap), "", "0", String.valueOf(ttlSeconds), "0");
        return result < 0 ? null : result.intValue();
    }

    private long execute(StringRedisTemplate redis, List<String> keys, long failureCode, String... args) {
        Long result = redis.execute(script, keys, args);
        return result == null ? failureCode : result;
    }
}
