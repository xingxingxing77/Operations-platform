package com.dev.mall.portal.service;

import cn.dev33.satoken.stp.SaTokenInfo;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dto.MemberPasswordUpdateParam;
import org.springframework.transaction.annotation.Transactional;

/**
 * 会员管理Service
 */
public interface UmsMemberService {
    /**
     * 根据用户名获取会员
     */
    UmsMember getByUsername(String username);

    /**
     * 根据会员编号获取会员
     */
    UmsMember getById(Long id);

    /**
     * 用户注册
     */
    @Transactional
    void register(String username, String password, String telephone, String authCode);

    /**
     * 生成验证码（批29 第二步起带场景）。
     *
     * @param scene {@code register} | {@code pwd-reset}；null/空按 {@code register}（H5 现在不传，必须照旧能跑）
     * @return 明文码<b>只给本地回显/日志通道用</b>，Redis 里存的是摘要
     */
    String generateAuthCode(String telephone, String scene);

    /**
     * 已登录改密（批29 甲组 C-1）。被改账号**只从会话取**，入参里没有手机号可自报。
     * 成功会作废该会员的登录会话（{@code keepCurrentSession=true} 时保留当前设备）。
     */
    @Transactional
    void updatePassword(MemberPasswordUpdateParam param);

    /**
     * 给回显用的当前会员信息（批30 N-8）：与 {@link #getCurrentMember()} 同形状，但**不含密码散列**。
     */
    UmsMember getCurrentMemberForDisplay();

    /**
     * 获取当前登录会员
     */
    UmsMember getCurrentMember();

    /**
     * 根据会员id修改会员积分
     */
    void updateIntegration(Long id,Integer integration);

    /**
     * 登录后获取token
     */
    SaTokenInfo login(String username, String password);

    /**
     * 登出功能
     */
    void logout();
}
