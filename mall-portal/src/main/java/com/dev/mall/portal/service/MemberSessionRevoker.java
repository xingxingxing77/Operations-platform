package com.dev.mall.portal.service;

import java.util.List;

/**
 * 会员会话作废的<b>可注入缝</b>（产品卡 P-35）。把 {@code StpMemberUtil} 的静态调用收成一个接口，
 * 使「注销成功后踢掉该会员全部会话」这条判据能在 A 档（零 sa-token 上下文）单测里被断言。
 *
 * <p>🔴 这只是把既有静态调用包了一层，<b>生产语义一字未改</b>：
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
