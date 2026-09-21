package com.dev.mall.portal.service;

import com.dev.mall.model.UmsMember;

/**
 * 会员信息缓存业务类
 */
public interface UmsMemberCacheService {
    /**
     * 删除会员用户缓存
     */
    void delMember(Long memberId);

    /**
     * 获取会员用户缓存
     */
    UmsMember getMember(Long memberId);

    /**
     * 设置会员用户缓存
     */
    void setMember(UmsMember member);

    /**
     * 设置验证码
     */
    void setAuthCode(String telephone, String authCode);

    /**
     * 获取验证码
     */
    String getAuthCode(String telephone);

    /**
     * 删除验证码：校验通过后一次性消费掉，避免同一个码被反复用来重置密码
     */
    void delAuthCode(String telephone);

    /**
     * 验证码配额计数（发送间隔、当日发送数、校验失败数）自增 1。
     *
     * @param counterName   计数器名，决定 Redis key 的中段
     * @param windowSeconds 计数窗口，key 首次创建（或残留了无 TTL 的脏 key）时按此设过期
     * @return 自增后的累计值；Redis 返回 null 时为 -1
     */
    long incrAuthCodeCounter(String telephone, String counterName, long windowSeconds);

    /**
     * 清零配额计数，例如校验成功后放行下一次失败重新计数
     */
    void delAuthCodeCounter(String telephone, String counterName);
}
