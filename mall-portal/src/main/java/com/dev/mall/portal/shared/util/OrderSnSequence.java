package com.dev.mall.portal.shared.util;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.portal.order.dao.PortalOrderDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;

/**
 * 订单号当日序号：普通下单与秒杀下单共用一份计数与恢复逻辑。
 *
 * <p>序号存在 Redis 按日期分键的计数器里（键不带过期时间，所以 {@code volatile-lru} 淘汰不了）。
 * 这里防的是 Redis 重启/丢数据或计数落后于库时从 1 重数、撞上已有订单号：
 * <ul>
 *   <li>键不在：先按库里当天最大序号用 SET NX 补计数，再 INCR（并发补种只有一个赢）；</li>
 *   <li>插入撞 {@code order_sn} 唯一键：再按同一条 SQL 把计数抬到不低于库里最大值，重生成单号重试一次，
 *       仍撞就抛明确错误 —— 不能让"当天后续下单持续失败"或重复号静默入库。</li>
 * </ul>
 */
@Component
public class OrderSnSequence {
    private static final Logger LOGGER = LoggerFactory.getLogger(OrderSnSequence.class);

    /** 只升不降：库里最大序号比当前计数大才抬上去（计数已跑在前面时不能被压回去，否则会重号）。 */
    static final RedisScript<Long> RAISE_TO_AT_LEAST = new DefaultRedisScript<>(
            "local cur = tonumber(redis.call('GET', KEYS[1]) or '0')\n"
                    + "local want = tonumber(ARGV[1])\n"
                    + "if cur < want then redis.call('SET', KEYS[1], want) return want end\n"
                    + "return cur",
            Long.class);

    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Autowired
    private PortalOrderDao portalOrderDao;
    @Value("${redis.database}")
    private String redisDatabase;
    @Value("${redis.key.orderId}")
    private String redisKeyOrderId;

    /**
     * 取当天下一个序号：键在就自增；键不在先按库里当天最大序号补计数（SET NX）再自增。
     * 空库首日 max=0，直接自增得到 1。
     */
    public long next(String date) {
        String key = key(date);
        if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
            long max = dbMaxSequence(date);
            if (max > 0) {
                stringRedisTemplate.opsForValue().setIfAbsent(key, String.valueOf(max));
            }
        }
        Long value = stringRedisTemplate.opsForValue().increment(key);
        if (value == null) {
            throw new IllegalStateException("订单号计数器自增失败：" + key);
        }
        return value;
    }

    /** 按库里当天最大序号把计数抬到不低于它（只升不降）。撞号后重试前调用。 */
    public void reseedFromDb(String date) {
        long max = dbMaxSequence(date);
        stringRedisTemplate.execute(RAISE_TO_AT_LEAST, List.of(key(date)), String.valueOf(max));
    }

    /**
     * 写订单；撞 {@code order_sn} 唯一键时补计数、重生成单号并重试一次，仍撞抛明确错误。
     * {@code regenerateSn} 由调用方给（单号格式规则仍留在各自的业务类里）。
     */
    public void insertReseedingOnDuplicate(OmsOrder order, OmsOrderMapper orderMapper, Runnable regenerateSn) {
        try {
            orderMapper.insert(order);
            return;
        } catch (DuplicateKeyException first) {
            if (!isOrderSnDuplicate(first)) {
                // 撞的是别的唯一键（例如下单请求号唯一索引）：不补计数、不改单号，原样交给调用方按各自语义处理
                throw first;
            }
            String date = dateOf(order.getOrderSn());
            LOGGER.warn("订单号撞唯一键，按库里当天最大序号补计数后重试一次 orderSn:{}", order.getOrderSn());
            reseedFromDb(date);
            regenerateSn.run();
            try {
                orderMapper.insert(order);
            } catch (DuplicateKeyException second) {
                if (!isOrderSnDuplicate(second)) {
                    throw second;
                }
                throw new IllegalStateException("订单号重复，补计数重试后仍失败：" + order.getOrderSn(), second);
            }
        }
    }

    /** 只认 order_sn 的唯一索引名；其它唯一键由调用方处理（见 R-P4-4 请求号唯一索引）。 */
    private static boolean isOrderSnDuplicate(DuplicateKeyException e) {
        Throwable cause = e.getMostSpecificCause() != null ? e.getMostSpecificCause() : e;
        String message = cause.getMessage();
        return message != null && message.contains("uk_order_sn");
    }

    private long dbMaxSequence(String date) {
        Long max = portalOrderDao.selectMaxOrderSnSequence(date);
        return max == null ? 0L : max;
    }

    /** 单号前 8 位就是日期；缺单号时退回今天（正常链路不会走到）。 */
    private String dateOf(String orderSn) {
        if (orderSn != null && orderSn.length() >= 8) {
            return orderSn.substring(0, 8);
        }
        return new SimpleDateFormat("yyyyMMdd").format(new Date());
    }

    String key(String date) {
        return redisDatabase + ":" + redisKeyOrderId + date;
    }
}
