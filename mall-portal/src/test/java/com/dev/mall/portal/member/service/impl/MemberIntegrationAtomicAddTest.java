package com.dev.mall.portal.member.service.impl;

import com.dev.mall.portal.member.service.impl.UmsMemberServiceImpl;

import com.dev.mall.mapper.UmsMemberLevelMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.portal.member.dao.UmsMemberDao;
import com.dev.mall.portal.member.service.UmsMemberCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证会员积分/成长值入账走 {@code UmsMemberDao} 的 SQL 原子自增，而不是对会员行做读-改-写。
 *
 * <p>旧实现是"读出现值 → Java 相加 → {@code updateByPrimaryKeySelective} 覆盖写回"：同一会员两笔
 * 入账并发到达（两个订单同时支付，或支付与评价两条链交叉）时各自读到同一个旧值，后提交的一笔会把
 * 先提交的一笔整个覆盖掉（丢失更新，且不留痕迹）。本测试验证的是接线方向：入账只许走 dao 的自增
 * SQL，不许再出现对会员行的读-改-写。真实 SQL 的算术正确性由 {@code PaymentCallbackIT} 在真库上验证。
 *
 * <p>不启动容器：mapper/dao 全部用 Mockito 替身，只验证调用接线。
 */
class MemberIntegrationAtomicAddTest {

    private final UmsMemberMapper memberMapper = mock(UmsMemberMapper.class);
    private final UmsMemberDao umsMemberDao = mock(UmsMemberDao.class);
    private final UmsMemberLevelMapper memberLevelMapper = mock(UmsMemberLevelMapper.class);
    private final UmsMemberCacheService memberCacheService = mock(UmsMemberCacheService.class);
    private final UmsMemberServiceImpl service = new UmsMemberServiceImpl();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "memberMapper", memberMapper);
        ReflectionTestUtils.setField(service, "umsMemberDao", umsMemberDao);
        ReflectionTestUtils.setField(service, "memberLevelMapper", memberLevelMapper);
        ReflectionTestUtils.setField(service, "memberCacheService", memberCacheService);
        // 等级晋升链会读等级表：返回空表即没有更高档位、不会触发晋升写库；晋升逻辑有自己的测试，这里只验证入账路径
        when(memberLevelMapper.selectByExample(any())).thenReturn(List.of());
    }

    private UmsMember member(int integration, int growth) {
        UmsMember member = new UmsMember();
        member.setId(7L);
        member.setIntegration(integration);
        member.setGrowth(growth);
        return member;
    }

    @Test
    @DisplayName("E段-批345：入账只走 dao 的原子自增，且**不再**对会员行做读-改-写覆盖（丢失更新的根因）")
    void atomicDaoIsTheOnlyWriter() {
        // 第一次读=入账前的现值；第二次读=原子写后的回读（供等级晋升判断）
        when(memberMapper.selectByPrimaryKey(7L)).thenReturn(member(100, 200), member(110, 205));

        service.addIntegrationAndGrowth(7L, 10, 5,
                IntegrationChangeSource.SHOPPING, "批345 原子入账单测");

        verify(umsMemberDao).addIntegrationAndGrowth(7L, 10, 5);
        verify(memberMapper, never()).updateByPrimaryKeySelective(any(UmsMember.class));
        verify(memberCacheService).delMember(7L);
    }

    @Test
    @DisplayName("E段-批345：回退（负数）走同一口 —— reverse 就是负增量的委托，不另开一条写路")
    void reverseDelegatesToTheSameAtomicIncrement() {
        when(memberMapper.selectByPrimaryKey(7L)).thenReturn(member(100, 200));

        service.reverseIntegrationAndGrowth(7L, 10, 5,
                IntegrationChangeSource.REFUND_REVERSAL, "批345 冲销委托单测");

        verify(umsMemberDao).addIntegrationAndGrowth(7L, -10, -5);
        verify(memberMapper, never()).updateByPrimaryKeySelective(any(UmsMember.class));
    }

    @Test
    @DisplayName("E段-批345：会员不存在 ⇒ 空操作（不上抛、dao 一次不调）—— P-23 的旁路口径不许被本改动带翻面")
    void missingMemberSkipsSilently() {
        when(memberMapper.selectByPrimaryKey(7L)).thenReturn(null);

        assertThatCode(() -> service.addIntegrationAndGrowth(7L, 10, 5,
                IntegrationChangeSource.SHOPPING, "批345 会员缺失跳过单测")).doesNotThrowAnyException();

        verify(umsMemberDao, never()).addIntegrationAndGrowth(anyLong(), anyInt(), anyInt());
    }
}
