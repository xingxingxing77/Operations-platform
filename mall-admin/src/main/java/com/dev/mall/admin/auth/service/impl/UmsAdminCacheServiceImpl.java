package com.dev.mall.admin.auth.service.impl;

import com.dev.mall.common.cache.CacheSpec;
import com.dev.mall.common.cache.StrictCacheClient;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.admin.auth.service.UmsAdminCacheService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.function.Function;

/**
 * 后台用户缓存：键映射与业务名在这一层，读穿/空值标记/互斥/抖动/回源名额全部交给
 * {@link StrictCacheClient}（mall-common 的共享组件）。
 *
 * <p>本类只剩三件事：拼业务键（编号转字符串）、给基准有效期（沿用 {@code redis.expire.common}）、
 * 把失效挂到事务提交之后。旧实现里"finally 直接删锁"不认持有者的缺陷随迁移消失 —— 锁的释放
 * 由组件的脚本比对令牌，只删自己那把。
 *
 * <p>键前缀从 {@code mall-dev:ums:admin:<id>} 换成 {@code mall-dev:cache:admin:<id>}（2026-12-12
 * 拍板"换新键前缀"）：旧键不带新前缀，靠自身 TTL 自然过期，不做批量删除。
 */
@Service
public class UmsAdminCacheServiceImpl implements UmsAdminCacheService {

    /** 业务名：既进键前缀，也进指标标签；同一业务名必须始终用同一套规格。 */
    static final String CACHE_BIZ = "admin";

    @Autowired
    private StrictCacheClient cacheClient;
    /** 基准有效期沿用原配置（默认一天），组件的抖动在此基础上 ±10%。 */
    @Value("${redis.expire.common}")
    private Long redisExpire;

    @Override
    public void delAdmin(Long adminId) {
        // 四个调用点当前都不在事务里（update/delete/updatePassword/logout 均无 @Transactional）；
        // 走提交后失效是给将来加事务兜底：有事务就等提交，没有就等价于立刻删。
        cacheClient.invalidateAfterCommit(spec(), String.valueOf(adminId));
    }

    @Override
    public UmsAdmin getAdminReadThrough(Long adminId, Function<Long, UmsAdmin> dbLoader) {
        return cacheClient.getOrLoad(spec(), String.valueOf(adminId), adminId, UmsAdmin.class, dbLoader);
    }

    private CacheSpec spec() {
        return CacheSpec.of(CACHE_BIZ, redisExpire);
    }
}
