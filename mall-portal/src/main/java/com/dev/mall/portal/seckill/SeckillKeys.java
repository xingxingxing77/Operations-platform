package com.dev.mall.portal.seckill;

import com.dev.mall.common.constant.SeckillKeyUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 秒杀相关 Redis 键。命名空间取 redis.database（当前为 mall-dev），
 * 与 UmsMemberCacheServiceImpl 等既有键保持同一前缀风格。
 * 拼法统一走 SeckillKeyUtil，admin 侧预热读写的是同一批键。
 */
@Component
public class SeckillKeys {
    @Value("${redis.database}")
    private String namespace;

    public String stock(Long sessionId, Long productId) {
        return SeckillKeyUtil.stock(namespace, sessionId, productId);
    }

    public String pass(Long sessionId, Long productId, Long memberId) {
        return SeckillKeyUtil.pass(namespace, sessionId, productId, memberId);
    }

    public String bought(Long sessionId, Long productId) {
        return SeckillKeyUtil.bought(namespace, sessionId, productId);
    }

    public String order(Long sessionId, Long productId, Long memberId) {
        return SeckillKeyUtil.order(namespace, sessionId, productId, memberId);
    }
}
