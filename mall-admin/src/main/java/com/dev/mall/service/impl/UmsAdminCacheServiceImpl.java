package com.dev.mall.service.impl;

import com.dev.mall.common.service.RedisService;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.service.UmsAdminCacheService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/**
 * 后台用户缓存与防穿透读穿的 Redis Service 实现。
 *
 * <p>{@link #getAdminReadThrough} 承载三条防护：空值标记防缓存穿透（库中不存在的 id 被反复重放时不次次打库）、
 * 重建互斥锁防缓存击穿（键过期瞬间并发重建只放一个请求进库）、TTL 抖动防缓存雪崩（同一批写入的键过期时刻被抖开）。
 * 失效路径只有 {@link #delAdmin}，仍由业务写侧在变更后主动调用。
 */
@Service
public class UmsAdminCacheServiceImpl implements UmsAdminCacheService {
    private static final Logger LOGGER = LoggerFactory.getLogger(UmsAdminCacheServiceImpl.class);

    /**
     * 空值标记。{@code RedisService} 的值序列化器是 Jackson，真实对象反序列化回来是 {@link UmsAdmin}，
     * 读穿路径上 String 只可能是这个标记；{@code get} 返回 null 表示键不存在，与标记是两回事。
     */
    private static final String NULL_SENTINEL = "__NULL__";
    /**
     * 空值标记的存活期。足以吸收对同一不存在 id 的重放；若期间该 id 真被新建，写侧变更会调
     * {@code delAdmin} 立即清掉，最坏也只是新用户在一个 TTL 内读不到缓存（数据仍以 DB 为准）。
     */
    private static final long NULL_TTL_SECONDS = 60L;
    /** 重建锁的存活期。只覆盖一次主键查询加一次写缓存，10 秒是宽裕上限；持锁进程挂掉靠它自愈。 */
    private static final long REBUILD_LOCK_TTL_SECONDS = 10L;
    /**
     * 拿不到重建锁时的重试节奏：等 50ms 再读一次缓存，共两轮。两轮后仍 miss 就兜底直查库——
     * 宁可多一次主键查询，也不把读请求做成失败或长阻塞（本闸门是"尽力而为"，不是硬保证）。
     */
    private static final long REBUILD_RETRY_WAIT_MS = 50L;
    private static final int REBUILD_RETRY_TIMES = 2;

    @Autowired
    private RedisService redisService;
    @Value("${redis.database}")
    private String REDIS_DATABASE;
    @Value("${redis.expire.common}")
    private Long REDIS_EXPIRE;
    @Value("${redis.key.admin}")
    private String REDIS_KEY_ADMIN;

    @Override
    public void delAdmin(Long adminId) {
        // 空值标记存在主键上，删主键即一并清掉；重建锁共用同一前缀派生，只靠自身 TTL 自灭（10 秒内重建已结束或持锁者已死）。
        redisService.del(adminKey(adminId));
    }

    /**
     * 读穿 + 三防：缓存命中直接回；空值标记直接回 null（不再打库）；miss 则拿互斥锁重建，
     * 拿不到锁的请求短暂等待读他人重建的结果，等不到才兜底直查库。
     */
    @Override
    public UmsAdmin getAdminReadThrough(Long adminId, Function<Long, UmsAdmin> dbLoader) {
        String key = adminKey(adminId);
        Object cached = redisService.get(key);
        if (cached instanceof UmsAdmin) {
            return (UmsAdmin) cached;
        }
        if (cached instanceof String) {
            // 空值标记：该 id 已确认库中不存在，直接回 null 不再打库
            return null;
        }
        String lockKey = key + ":rebuildLock";
        for (int attempt = 0; attempt < REBUILD_RETRY_TIMES; attempt++) {
            if (Boolean.TRUE.equals(redisService.setIfAbsent(lockKey, 1, REBUILD_LOCK_TTL_SECONDS))) {
                return rebuildUnderLock(key, lockKey, adminId, dbLoader);
            }
            try {
                Thread.sleep(REBUILD_RETRY_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            cached = redisService.get(key);
            if (cached instanceof UmsAdmin) {
                return (UmsAdmin) cached;
            }
            if (cached instanceof String) {
                return null;
            }
        }
        // 兜底：锁一直拿不到且他人也没重建出来。直查库但不再写缓存，避免与持锁者的写入竞争出旧值。
        LOGGER.warn("读穿重建锁未取得，兜底直查库 adminId:{}", adminId);
        return dbLoader.apply(adminId);
    }

    /** 持锁重建：先双检（排队等待期间前一个持锁者可能已完成重建），再查库写缓存并释放锁。 */
    private UmsAdmin rebuildUnderLock(String key, String lockKey, Long adminId, Function<Long, UmsAdmin> dbLoader) {
        try {
            Object cached = redisService.get(key);
            if (cached instanceof UmsAdmin) {
                return (UmsAdmin) cached;
            }
            if (cached instanceof String) {
                return null;
            }
            UmsAdmin loaded = dbLoader.apply(adminId);
            if (loaded == null) {
                redisService.set(key, NULL_SENTINEL, NULL_TTL_SECONDS);
                return null;
            }
            redisService.set(key, loaded, jitteredExpireSeconds());
            return loaded;
        } finally {
            redisService.del(lockKey);
        }
    }

    /**
     * 缓存 TTL 在基准值 ±10% 内取随机：同一时刻写入的键，过期时刻被抖开，
     * 不会在同一秒集体失效、把读流量同时砸向 DB（缓存雪崩）。
     */
    private long jitteredExpireSeconds() {
        long jitter = REDIS_EXPIRE / 10;
        return REDIS_EXPIRE + ThreadLocalRandom.current().nextLong(-jitter, jitter);
    }

    private String adminKey(Long adminId) {
        return REDIS_DATABASE + ":" + REDIS_KEY_ADMIN + ":" + adminId;
    }
}
