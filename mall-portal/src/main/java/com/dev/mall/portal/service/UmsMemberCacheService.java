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
     * 存验证码摘要（批29 第二步）。🔴 存的是 {@code SHA-256(code|telephone|scene)} 的十六进制，
     * <b>服务端不落可反读的明文码</b> —— 这是把「回显开关」从"必需"变成"纯调试件"的关键：
     * 验证只需要比对摘要，不需要知道原文（契约 06 §3）。
     *
     * @param scene 场景段（{@code register} / {@code pwd-reset}），🔴 两个场景的键物理分开，
     *              否则"申请注册"拿到的码可以直接喂给改密（混淆代理）
     */
    void setAuthCode(String telephone, String scene, String codeHash);

    /**
     * 一次性消费：比较 + 删除<b>在 Redis 侧一次做完</b>（Lua CAS），不是"先 GET 再 DEL"。
     *
     * @param codeHash 由业务层用同一套拼接式算出的摘要
     * @return true = 码正确且这条凭据已被消费（第二次喂同一个码必然 false）
     */
    boolean consumeAuthCode(String telephone, String scene, String codeHash);

    /** 作废某场景下未消费的验证码（试错封顶后用） */
    void delAuthCode(String telephone, String scene);

    /**
     * 作废该手机号<b>全部场景</b>的在途验证码（06 §4：改密/找回之后，攻击者手上"上一次的码"不该还能用）。
     */
    void delAuthCodeAllScenes(String telephone);

    /**
     * 验证码配额计数（发送间隔、当日发送数、校验失败数）自增 1。
     *
     * @param scene         🔴 计数键也带场景段 —— 否则注册侧试错会把改密侧配额烧掉（互相烧配额也是一种拒服）
     * @param counterName   计数器名，决定 Redis key 的中段
     * @param windowSeconds 计数窗口，key 首次创建（或残留了无 TTL 的脏 key）时按此设过期
     * @return 自增后的累计值；Redis 返回 null 时为 -1
     */
    long incrAuthCodeCounter(String telephone, String scene, String counterName, long windowSeconds);

    /** 清零配额计数，例如校验成功后放行下一次失败重新计数 */
    void delAuthCodeCounter(String telephone, String scene, String counterName);

    /**
     * 存自助找回的一次性凭据（批29 第三步 C-2）。🔴 <b>值里只有 token 的摘要</b>，明文 token 只出现在
     * 交给 {@code SmsChannel} 投递的那一次（06 §3「Redis 里只存其哈希」）。
     *
     * @param tokenRecord 已经拼好的值：token 摘要、memberId、发起侧 ipHash 三段以竖线分隔（顺序不可改，
     *                    Lua 按摘要的定长 64 位切它）
     * @param ttlSeconds  有效期，契约上限 15 分钟（配置 {@code mall.member.reset-token-ttl-seconds}）
     */
    void setResetToken(String telephone, String tokenRecord, long ttlSeconds);

    /**
     * 一次性消费 reset 凭据：比较摘要与删除<b>在 Redis 侧一次做完</b>（Lua），改的就是「同一个 token 用两次」。
     *
     * @param tokenHash 提交上来的明文 token 的摘要（比对只在这一层做，服务侧拿不到存储值）
     * @return 命中则返回 {@code <memberId>|<ipHash>} 并<b>已作废该凭据</b>；不命中或已过期返回 {@code null}
     */
    String consumeResetToken(String telephone, String tokenHash);

    /** 作废该手机号在途的 reset 凭据（改密成功/试错封顶/A 链路改完密之后都要清，06 §4） */
    void delResetToken(String telephone);
}
