package com.dev.mall.portal.service;

import com.dev.mall.common.exception.Asserts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.regex.Pattern;

/**
 * 下单提交幂等闸门（批30 N-7）。
 *
 * <p>🔴 为什么必须有：改前连点两次"提交订单"会<b>各生成一单并各锁一份库存</b>——
 * {@code OrderParam} 里没有任何幂等字段，锁库存那步（{@code lockSkuStock}）也没有守卫。
 * 契约给的形态是「请求头 {@code X-Mall-Order-Idem} + Redis SETNX，TTL 120 s，重复请求回首单 id」，
 * ⛔ <b>不加数据库唯一索引</b>（那属 DDL，本仓禁令）。
 *
 * <p>⚪ 与支付侧 {@link PaymentIdempotentGuard} 的区别要说清：那一枚靠<b>条件 UPDATE 影响行数</b>做幂等
 * （钱只有一次可扣，DB 天然能判）；下单没有这种"只允许发生一次"的行可改（是新插入），所以只能用外部闸门。
 * 因此<b>这一枚是"尽力而为"</b>：两个请求真并发落在同一毫秒、都在 SETNX 之后各自插入时仍可能各成一单——
 * 想彻底堵只有唯一索引（DDL）。它挡的是"用户连点/前端重发"这个真实场景，不承诺跨进程严格一次。
 *
 * <p>🔴 键里必须带 memberId：否则两个人恰好用了同一个字符串当键，后者会拿到前者的订单 id。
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

    /** 一次申请的结论：要么"我拿到锁了"，要么"这单已经有人提交过（可能还在处理中）" */
    public record Claim(boolean acquired, boolean inFlight, Long existingOrderId) {
        public boolean duplicate() {
            return !acquired && !inFlight;
        }
    }

    /**
     * 尝试占位。
     *
     * @param rawKey   请求头原值；{@code null}/空白 ⇒ 返回 {@code null} 表示<b>不启用幂等</b>（H5 现在就不带）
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

    /** 订单插完把 id 写回同一枚键（TTL 不变），后续同键请求据此回首单 */
    public void rememberOrderId(String rawKey, Long memberId, Long orderId) {
        if (rawKey == null || rawKey.isBlank() || orderId == null) {
            return;
        }
        String key = keyOf(rawKey, memberId);
        Long remain = stringRedisTemplate.getExpire(key);
        // remain<=0 说明键刚好过期了：重新落一枚，别把 TTL 写成无限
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
