package com.dev.mall.portal.member.service;

import java.util.List;

/**
 * 会员会话作废的可注入接口：把 {@code StpMemberUtil} 的静态调用收拢成一个接口，
 * 使「注销成功后踢掉该会员全部会话」这类行为能在没有 sa-token 上下文的单元测试中用桩实现验证。
 *
 * <p>它只是把既有静态调用包了一层，生产语义不变：
 * 真实实现的每个方法体都等同于 {@code UmsMemberServiceImpl} 原先直接调用的那几行。
 */
public interface MemberSessionRevoker {

    /** 该会员当前全部 token；无会话返回空表 */
    List<String> tokensOf(Long memberId);

    /** 当前请求携带的 token 值（可能为 null） */
    String currentToken();

    /** 作废该会员的全部会话（全端登出） */
    void revokeAll(Long memberId);

    /** 作废单个 token（保留当前会话时用） */
    void revokeByToken(String tokenValue);
}
