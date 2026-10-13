package com.dev.mall.portal.service.impl;

import com.dev.mall.mapper.UmsMemberLevelMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dao.UmsMemberDao;
import com.dev.mall.portal.service.UmsMemberCacheService;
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
 * 批345 · E 段复核（后端 E1）：积分/成长值入账改走**原子自增口**（{@code UmsMemberDao}）。
 *
 * <p>改前是"读现值 → Java 相加 → {@code updateByPrimaryKeySelective} 覆盖写"：同一会员两笔入账
 * （两个订单并发支付 / 支付与评价两条链）各自读到同一旧值时，后提交的那笔把先提交的整笔覆盖
 * （blind write，丢失更新，且无痕）。本类钉的是**接线方向**：入账只许走 dao 的 SQL 自增、
 * 不许再有对会员行的读-改-写；真 SQL 的算术面在 {@code PaymentCallbackIT} 的真库格里量。
 *
 * <p>零容器：三条 mapper/dao 替身，纯接线。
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
        // 晋升链读等级表：空表 ⇒ 无更高档 ⇒ 不写（P-39 的晋升本身归它自己的判据，这里只钉入账那条路）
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

        service.addIntegrationAndGrowth(7L, 10, 5);

        verify(umsMemberDao).addIntegrationAndGrowth(7L, 10, 5);
        verify(memberMapper, never()).updateByPrimaryKeySelective(any(UmsMember.class));
        verify(memberCacheService).delMember(7L);
    }

    @Test
    @DisplayName("E段-批345：回退（负数）走同一口 —— reverse 就是负增量的委托，不另开一条写路")
    void reverseDelegatesToTheSameAtomicIncrement() {
        when(memberMapper.selectByPrimaryKey(7L)).thenReturn(member(100, 200));

        service.reverseIntegrationAndGrowth(7L, 10, 5);

        verify(umsMemberDao).addIntegrationAndGrowth(7L, -10, -5);
        verify(memberMapper, never()).updateByPrimaryKeySelective(any(UmsMember.class));
    }

    @Test
    @DisplayName("E段-批345：会员不存在 ⇒ 空操作（不上抛、dao 一次不调）—— P-23 的旁路口径不许被本改动带翻面")
    void missingMemberSkipsSilently() {
        when(memberMapper.selectByPrimaryKey(7L)).thenReturn(null);

        assertThatCode(() -> service.addIntegrationAndGrowth(7L, 10, 5)).doesNotThrowAnyException();

        verify(umsMemberDao, never()).addIntegrationAndGrowth(anyLong(), anyInt(), anyInt());
    }
}
