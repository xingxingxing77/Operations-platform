package com.dev.mall.portal.seckill;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 单次原子完成「通行证 → 限购 → 库存」的扣减脚本封装。
 * 时间窗与参数合法性由 Java 侧先判（省一次 Redis 往返），不进脚本。
 */
@Component
public class SeckillGrabScript {

    public static final long OK = 1L;
    public static final long NO_STOCK = -1L;
    public static final long NO_PASS = -2L;
    public static final long OVER_LIMIT = -3L;

    private final RedisScript<Long> script;

    public SeckillGrabScript() {
        DefaultRedisScript<Long> redisScript = new DefaultRedisScript<>();
        redisScript.setLocation(new ClassPathResource("lua/seckill-grab.lua"));
        redisScript.setResultType(Long.class);
        try {
            redisScript.afterPropertiesSet();
        } catch (Exception e) {
            throw new IllegalStateException("秒杀扣减脚本加载失败", e);
        }
        this.script = redisScript;
    }

    public long grab(StringRedisTemplate redis, String stockKey, String passKey, String boughtKey,
                     int quantity, String memberId, int limit) {
        Long result = redis.execute(script, List.of(stockKey, passKey, boughtKey),
                String.valueOf(quantity), memberId, String.valueOf(limit));
        return result == null ? NO_STOCK : result;
    }

    /**
     * DB 事务回滚后回退 Redis 侧已扣的量；通行证不恢复，由用户重新领取
     */
    public void rollback(StringRedisTemplate redis, String stockKey, String boughtKey, String memberId, int quantity) {
        redis.opsForValue().increment(stockKey, quantity);
        redis.opsForHash().increment(boughtKey, memberId, -quantity);
    }
}
