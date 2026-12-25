package com.dev.mall.admin.auth.service;

import com.dev.mall.model.UmsAdmin;

import java.util.function.Function;

/**
 * 后台用户缓存操作类
 */
public interface UmsAdminCacheService {
    /**
     * 删除后台用户缓存
     */
    void delAdmin(Long adminId);

    /**
     * 读穿获取后台用户：miss 时用 {@code dbLoader} 重建缓存；库中不存在时写短 TTL 空值标记，防同一 id 反复查库。
     */
    UmsAdmin getAdminReadThrough(Long adminId, Function<Long, UmsAdmin> dbLoader);
}
