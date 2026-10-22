package com.dev.mall.portal.service.impl;

import com.dev.mall.common.annotation.CacheException;
import com.dev.mall.common.service.RedisService;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.constant.AuthCodeScene;
import com.dev.mall.portal.service.UmsMemberCacheService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * 会员缓存与验证码存取的 Redis Service 实现。
 *
 * <p>会员对象走 {@link RedisService}，验证码与重置凭据走 {@link StringRedisTemplate}；
 * 所有验证码方法都带 @CacheException，Redis 故障时只让缓存操作本身失败，不向上抛出阻塞业务。
 */
@Service
public class UmsMemberCacheServiceImpl implements UmsMemberCacheService {
    /**
     * 一次性消费验证码的原子动作：比较与删除必须在 Redis 侧一次做完。
     * 若改成「先 GET 再 DEL」，同一个验证码可能在并发下被消费两次（两条请求都读到、都判通过、都改成密码）。
     */
    private static final RedisScript<Long> CONSUME_IF_MATCHES = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class);

    /**
     * 重置凭据的一次性消费：值的前 64 位是 token 摘要（{@code ResetTokenDigest.ofToken} 的定长），
     * 命中则在<b>同一条脚本里删掉</b>并返回后半段（{@code memberId|ipHash}）。
     * 按定长切值而不是按分隔符找：摘要长度由 SHA-256 决定，修改它等于变更存储格式。
     */
    private static final RedisScript<String> CONSUME_RESET_TOKEN = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1])\n"
                    + "if v and string.sub(v, 1, 64) == ARGV[1] then\n"
                    + "  redis.call('DEL', KEYS[1])\n"
                    + "  return string.sub(v, 66)\n"
                    + "end\n"
                    + "return nil",
            String.class);

    @Autowired
    private RedisService redisService;
    /**
     * 验证码这条路单独走 {@link StringRedisTemplate}：值是 SHA-256 的十六进制<b>裸串</b>，
     * 而 {@code RedisService} 那套模板的 value 序列化器是 Jackson（会加引号），
     * Lua 里比较的是 Redis 侧的原始字节，因此存与比必须同一个模板。秒杀额度 CAS 用的是同一个模板（{@code SeckillQuotaCas}）。
     */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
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
    public void setAuthCode(String telephone, String scene, String codeHash) {
        stringRedisTemplate.opsForValue().set(authCodeKey(telephone, scene), codeHash,
                Duration.ofSeconds(REDIS_EXPIRE_AUTH_CODE));
    }

    @CacheException
    @Override
    public boolean consumeAuthCode(String telephone, String scene, String codeHash) {
        Long deleted = stringRedisTemplate.execute(CONSUME_IF_MATCHES, List.of(authCodeKey(telephone, scene)), codeHash);
        return deleted != null && deleted > 0L;
    }

    @CacheException
    @Override
    public void delAuthCode(String telephone, String scene) {
        stringRedisTemplate.delete(authCodeKey(telephone, scene));
    }

    @CacheException
    @Override
    public void delAuthCodeAllScenes(String telephone) {
        for (String scene : List.of(AuthCodeScene.REGISTER, AuthCodeScene.PWD_RESET)) {
            stringRedisTemplate.delete(authCodeKey(telephone, scene));
        }
    }

    @CacheException
    @Override
    public long incrAuthCodeCounter(String telephone, String scene, String counterName, long windowSeconds) {
        String key = counterKey(telephone, scene, counterName);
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
    public void delAuthCodeCounter(String telephone, String scene, String counterName) {
        redisService.del(counterKey(telephone, scene, counterName));
    }

    /** 键里带 scene，注册与找回密码两个场景的验证码互不通用。 */
    private String authCodeKey(String telephone, String scene) {
        return REDIS_DATABASE + ":" + REDIS_KEY_AUTH_CODE + ":" + scene + ":" + telephone;
    }

    @CacheException
    @Override
    public void setResetToken(String telephone, String tokenRecord, long ttlSeconds) {
        stringRedisTemplate.opsForValue().set(resetTokenKey(telephone), tokenRecord, Duration.ofSeconds(ttlSeconds));
    }

    @CacheException
    @Override
    public String consumeResetToken(String telephone, String tokenHash) {
        return stringRedisTemplate.execute(CONSUME_RESET_TOKEN, List.of(resetTokenKey(telephone)), tokenHash);
    }

    @CacheException
    @Override
    public void delResetToken(String telephone) {
        stringRedisTemplate.delete(resetTokenKey(telephone));
    }

    /**
     * 一个手机号<b>同时只有一枚在途重置凭据</b>：键按手机号派生，重新申请即覆盖旧的；
     * 「连续输错若干次作废凭据」也依赖这个键唯一才能一步做到。
     */
    private String resetTokenKey(String telephone) {
        return REDIS_DATABASE + ":" + REDIS_KEY_AUTH_CODE + ":reset:" + telephone;
    }

    private String counterKey(String telephone, String scene, String counterName) {
        return REDIS_DATABASE + ":" + REDIS_KEY_AUTH_CODE + ":" + counterName + ":" + scene + ":" + telephone;
    }
}
