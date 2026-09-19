package com.dev.mall.portal.seckill;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 秒杀相关 Redis 键。命名空间取 redis.database（当前为 mall-dev），
 * 与 UmsMemberCacheServiceImpl 等既有键保持同一前缀风格。
 */
@Component
public class SeckillKeys {
    @Value("${redis.database}")
    private String namespace;

    public String stock(Long sessionId, Long productId) {
        return prefix() + ":stock:" + sessionId + ":" + productId;
    }

    public String pass(Long sessionId, Long productId, Long memberId) {
        return prefix() + ":pass:" + sessionId + ":" + productId + ":" + memberId;
    }

    public String bought(Long sessionId, Long productId) {
        return prefix() + ":bought:" + sessionId + ":" + productId;
    }

    public String order(Long sessionId, Long productId, Long memberId) {
        return prefix() + ":order:" + sessionId + ":" + productId + ":" + memberId;
    }

    private String prefix() {
        return namespace + ":seckill";
    }
}
