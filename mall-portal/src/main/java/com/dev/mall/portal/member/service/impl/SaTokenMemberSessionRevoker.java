package com.dev.mall.portal.member.service.impl;

import com.dev.mall.portal.member.service.MemberSessionRevoker;
import com.dev.mall.portal.shared.util.StpMemberUtil;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * {@link MemberSessionRevoker} 的 sa-token 实现：逐行等价于原 {@code UmsMemberServiceImpl.revokeSessions}
 * 里那几处静态调用（{@code StpMemberUtil.getTokenValueListByLoginId / logout / getTokenValue / logoutByTokenValue}）。
 */
@Component
public class SaTokenMemberSessionRevoker implements MemberSessionRevoker {

    @Override
    public List<String> tokensOf(Long memberId) {
        return StpMemberUtil.getTokenValueListByLoginId(memberId);
    }

    @Override
    public String currentToken() {
        return StpMemberUtil.getTokenValue();
    }

    @Override
    public void revokeAll(Long memberId) {
        StpMemberUtil.logout(memberId);
    }

    @Override
    public void revokeByToken(String tokenValue) {
        StpMemberUtil.logoutByTokenValue(tokenValue);
    }
}
