package com.dev.mall.portal.service.impl;

import com.dev.mall.common.annotation.CacheException;
import com.dev.mall.common.service.RedisService;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.UmsMemberCacheService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * UmsMemberCacheService实现类
 */
@Service
public class UmsMemberCacheServiceImpl implements UmsMemberCacheService {
    @Autowired
    private RedisService redisService;
    @Value("${redis.database}")
    private String REDIS_DATABASE;
    @Value("${redis.expire.common}")
    private Long REDIS_EXPIRE;
    @Value("${redis.expire.authCode}")
    private Long REDIS_EXPIRE_AUTH_CODE;
    @Value("${redis.key.member}")
    private String REDIS_KEY_MEMBER;
    @Value("${redis.key.authCode}")
    private String REDIS_KEY_AUTH_CODE;

    @Override
    public void delMember(Long memberId) {
        String key = REDIS_DATABASE + ":" + REDIS_KEY_MEMBER + ":" + memberId;
        redisService.del(key);
    }

    @Override
    public UmsMember getMember(Long memberId) {
        String key = REDIS_DATABASE + ":" + REDIS_KEY_MEMBER + ":" + memberId;
        return (UmsMember) redisService.get(key);
    }

    @Override
    public void setMember(UmsMember member) {
        String key = REDIS_DATABASE + ":" + REDIS_KEY_MEMBER + ":" + member.getId();
        redisService.set(key, member, REDIS_EXPIRE);
    }

    @CacheException
    @Override
    public void setAuthCode(String telephone, String authCode) {
        redisService.set(authCodeKey(telephone), authCode, REDIS_EXPIRE_AUTH_CODE);
    }

    @CacheException
    @Override
    public String getAuthCode(String telephone) {
        return (String) redisService.get(authCodeKey(telephone));
    }

    @CacheException
    @Override
    public void delAuthCode(String telephone) {
        redisService.del(authCodeKey(telephone));
    }

    @CacheException
    @Override
    public long incrAuthCodeCounter(String telephone, String counterName, long windowSeconds) {
        String key = counterKey(telephone, counterName);
        Long count = redisService.incr(key, 1);
        if (count == null) {
            return -1L;
        }
        Long ttl = redisService.getExpire(key);
        // count==1 之外的补偿分支是给「incr 成功但进程在 expire 前挂掉」留的：
        // 没有 TTL 的计数键会把该手机号永久锁死
        if (count == 1L || (ttl != null && ttl < 0)) {
            redisService.expire(key, windowSeconds);
        }
        return count;
    }

    @CacheException
    @Override
    public void delAuthCodeCounter(String telephone, String counterName) {
        redisService.del(counterKey(telephone, counterName));
    }

    private String authCodeKey(String telephone) {
        return REDIS_DATABASE + ":" + REDIS_KEY_AUTH_CODE + ":" + telephone;
    }

    private String counterKey(String telephone, String counterName) {
        return REDIS_DATABASE + ":" + REDIS_KEY_AUTH_CODE + ":" + counterName + ":" + telephone;
    }
}
