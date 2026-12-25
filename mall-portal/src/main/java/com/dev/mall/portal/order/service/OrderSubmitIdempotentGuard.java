package com.dev.mall.portal.order.service;

import com.dev.mall.common.exception.Asserts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.regex.Pattern;

/**
 * 下单提交幂等闸门：用 Redis SETNX 防止同一请求重复下单。
 *
 * <p>为什么必须有：此前连点两次"提交订单"会<b>各生成一单并各锁一份库存</b>——
 * {@code OrderParam} 里没有任何幂等字段，锁库存那步（{@code lockSkuStock}）也没有守卫。
 * 实现形态：请求头 {@code X-Mall-Order-Idem} 作为幂等键 + Redis SETNX，TTL 默认 120 秒，
 * 重复请求回首单 id。2026-12-15 R-P4-4 起数据库另加唯一索引 {@code uk_member_submit_request_no}
 * （{@code member_id, submit_request_no}）兜底：Redis 键丢了或并发越过闸门时由它保证同请求号只有一单。
 *
 * <p>与支付侧 {@link PaymentIdempotentGuard} 的区别要说清：那一个靠<b>条件 UPDATE 影响行数</b>做幂等
 * （钱只有一次可扣，数据库天然能判）；下单是新插入，没有这种"只允许发生一次"的行可改，所以只能用外部闸门。
 * 因此<b>本闸门是"尽力而为"</b>（DB 唯一索引兜底并发那一小段）：两个请求真并发落在同一毫秒时
 * 由 {@code oms_order.submit_request_no} 的唯一约束保证只落一单。它挡的是"用户连点/前端重发"这个真实场景。
 *
 * <p>幂等键里必须带 memberId：否则两个人恰好用了同一个字符串当键，后者会拿到前者的订单 id。
 */
@Component
public class OrderSubmitIdempotentGuard {

    /** 首单还没插完时的占位值：区分"正在处理中"与"已完成、可回首单 id" */
    private static final String IN_FLIGHT = "pending";
    /** 只允许安全字符，且长度受限——这个串会直接拼进 Redis key */
    private static final Pattern KEY_SHAPE = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Value("${redis.database}")
    private String redisDatabase;
    @Value("${mall.order.idem-ttl-seconds:120}")
    private long ttlSeconds;

    /**
     * 失败时只释放仍处于 pending 的占位：比较与删除在 Redis 侧一次做完，
     * 避免把并发中刚被别人改成订单 id 的键误删（那是首单已落库的结果，必须保留给重复请求回首单）。
     */
    private static final RedisScript<Long> RELEASE_IN_FLIGHT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class);

    /** 一次申请的结论：要么"我拿到锁了"，要么"这单已经有人提交过（可能还在处理中）" */
    public record Claim(boolean acquired, boolean inFlight, Long existingOrderId) {
        public boolean duplicate() {
            return !acquired && !inFlight;
        }
    }

    /**
     * 尝试占位。
     *
     * @param rawKey  请求头原值；{@code null} 或空白时返回 {@code null}，表示<b>不启用幂等</b>（H5 端目前就不带该头）
     * @return {@code null} = 未启用；否则本次申请的结论
     */
    public Claim tryClaim(String rawKey, Long memberId) {
        if (rawKey == null || rawKey.isBlank()) {
            return null;
        }
        String key = keyOf(rawKey, memberId);
        Boolean first = stringRedisTemplate.opsForValue().setIfAbsent(key, IN_FLIGHT, Duration.ofSeconds(ttlSeconds));
        if (Boolean.TRUE.equals(first)) {
            return new Claim(true, false, null);
        }
        String existing = stringRedisTemplate.opsForValue().get(key);
        if (existing == null || IN_FLIGHT.equals(existing)) {
            // 先到的那个请求还没插完：不能编一个订单号给调用方
            return new Claim(false, true, null);
        }
        return new Claim(false, false, Long.valueOf(existing));
    }

    /**
     * 本次占位失败（校验拒绝/事务异常）时释放 pending 占位，让同键重试能重新进入校验，
     * 不会在 120 秒内被「订单正在处理中」误拦；非 pending（已写入首单 id）不删。
     */
    public void releaseClaim(String rawKey, Long memberId) {
        if (rawKey == null || rawKey.isBlank()) {
            return;
        }
        String key = keyOf(rawKey, memberId);
        stringRedisTemplate.execute(RELEASE_IN_FLIGHT, java.util.List.of(key), IN_FLIGHT);
    }

    /** 订单插完把 id 写回同一枚键（TTL 不变），后续同键请求据此回首单 */
    public void rememberOrderId(String rawKey, Long memberId, Long orderId) {
        if (rawKey == null || rawKey.isBlank() || orderId == null) {
            return;
        }
        String key = keyOf(rawKey, memberId);
        Long remain = stringRedisTemplate.getExpire(key);
        // remain<=0 说明键刚好过期了：重新写入并给完整 TTL，别把过期时间写成无限
        stringRedisTemplate.opsForValue().set(key, String.valueOf(orderId),
                Duration.ofSeconds(remain != null && remain > 0 ? remain : ttlSeconds));
    }

    private String keyOf(String rawKey, Long memberId) {
        String trimmed = rawKey.trim();
        if (!KEY_SHAPE.matcher(trimmed).matches()) {
            Asserts.fail("幂等键不合法（只允许 8~64 位的字母、数字、下划线或减号）");
        }
        return redisDatabase + ":order:idem:" + memberId + ":" + trimmed;
    }
}
