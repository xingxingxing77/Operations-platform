package com.dev.mall.portal.member.service.impl;

import com.dev.mall.portal.member.service.impl.UmsMemberServiceImpl;

import com.dev.mall.mapper.UmsMemberLevelMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberLevel;
import com.dev.mall.model.UmsMemberLevelExample;
import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.portal.member.dao.UmsMemberDao;
import com.dev.mall.portal.member.service.UmsMemberCacheService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 成长值入账后的补晋升（单元测试：真实的 {@code UmsMemberServiceImpl} + Mockito 桩掉三个协作者）。
 *
 * <p>背景缺陷：member_level_id 只在注册那次写入，成长值一路增长而等级永远不动，
 * 出现「普通会员」与「已是最高等级」同屏的矛盾。本类固定晋升的四条规则：
 * 跨档升 / 未达门槛不升 / 只升不降 / 已是最高档不写库。
 *
 * <p>等级查询桩不是返回固定表：它按传进 {@code selectByExample} 的 Example 里的真实条件
 * （{@code growth_point <=} 的 bound）过滤并降序排列——主代码把 bound 传错，相关用例就会失败。
 * 另用 ArgumentCaptor 直接断言查询条件串与 orderBy 的形状。
 */
class MemberLevelPromotionTest {

    private static final long MEMBER_ID = 7201L;

    private static final UmsMemberLevel NORMAL = level(4L, "普通会员", 1);
    private static final UmsMemberLevel GOLD = level(1L, "黄金会员", 1000);
    private static final UmsMemberLevel PLATINUM = level(2L, "白金会员", 5000);
    private static final UmsMemberLevel DIAMOND = level(3L, "钻石会员", 15000);

    private static UmsMemberLevel level(long id, String name, int growthPoint) {
        UmsMemberLevel l = new UmsMemberLevel();
        l.setId(id);
        l.setName(name);
        l.setGrowthPoint(growthPoint);
        return l;
    }

    private UmsMember member;
    private UmsMemberMapper memberMapper;
    private UmsMemberLevelMapper memberLevelMapper;
    private UmsMemberDao umsMemberDao;
    private UmsMemberServiceImpl service;

    @BeforeEach
    void install() {
        member = new UmsMember();
        member.setId(MEMBER_ID);
        member.setMemberLevelId(NORMAL.getId());
        member.setIntegration(0);
        member.setGrowth(0);

        memberMapper = Mockito.mock(UmsMemberMapper.class);
        memberLevelMapper = Mockito.mock(UmsMemberLevelMapper.class);
        when(memberMapper.selectByPrimaryKey(MEMBER_ID)).thenReturn(member);
        when(memberLevelMapper.selectByPrimaryKey(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            for (UmsMemberLevel l : List.of(NORMAL, GOLD, PLATINUM, DIAMOND)) {
                if (l.getId().equals(id)) {
                    return l;
                }
            }
            return null;
        });
        // 桩按 Example 里的真实条件模拟 SQL：缺 growth_point <= 条件就返回空表——主代码不传 bound 时这里为空，测试会失败
        when(memberLevelMapper.selectByExample(any())).thenAnswer(inv -> {
            UmsMemberLevelExample ex = inv.getArgument(0);
            Integer bound = null;
            for (UmsMemberLevelExample.Criteria c : ex.getOredCriteria()) {
                for (UmsMemberLevelExample.Criterion crit : c.getCriteria()) {
                    if ("growth_point <=".equals(crit.getCondition())) {
                        bound = (Integer) crit.getValue();
                    }
                }
            }
            if (bound == null) {
                return new ArrayList<UmsMemberLevel>();
            }
            List<UmsMemberLevel> reachable = new ArrayList<>();
            for (UmsMemberLevel l : List.of(NORMAL, GOLD, PLATINUM, DIAMOND)) {
                if (l.getGrowthPoint() <= bound) {
                    reachable.add(l);
                }
            }
            reachable.sort((a, b) -> Integer.compare(b.getGrowthPoint(), a.getGrowthPoint()));
            return reachable;
        });

        service = new UmsMemberServiceImpl();
        ReflectionTestUtils.setField(service, "memberMapper", memberMapper);
        ReflectionTestUtils.setField(service, "memberLevelMapper", memberLevelMapper);
        ReflectionTestUtils.setField(service, "memberCacheService", Mockito.mock(UmsMemberCacheService.class));
        // 入账走 UmsMemberDao 的原子 SQL 自增——替身按"真 SQL 会做的事"直接改这份 member：
        // 增量加上后再被主代码回读，晋升判断拿到的仍是新成长值，各用例的语义不变。
        umsMemberDao = Mockito.mock(UmsMemberDao.class);
        Mockito.when(umsMemberDao.addIntegrationAndGrowth(any(), any(), any())).thenAnswer(inv -> {
            member.setIntegration(member.getIntegration() + (Integer) inv.getArgument(1));
            member.setGrowth(member.getGrowth() + (Integer) inv.getArgument(2));
            return 1;
        });
        ReflectionTestUtils.setField(service, "umsMemberDao", umsMemberDao);
    }

    /** 捕获 memberMapper 收到的全部更新（入账已改走 UmsMemberDao，这里通常只剩等级那一笔）。 */
    private List<UmsMember> capturedUpdates() {
        ArgumentCaptor<UmsMember> captor = ArgumentCaptor.forClass(UmsMember.class);
        verify(memberMapper, Mockito.atLeastOnce()).updateByPrimaryKeySelective(captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("批221 判据①：990 +20 ⇒ 1010 跨过 1000 门槛 ⇒ member_level_id 升黄金，且成长值那笔先落")
    void crossingThresholdPromotes() {
        member.setGrowth(990);

        service.addIntegrationAndGrowth(MEMBER_ID, 0, 20,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升单测夹具入账");

        InOrder inOrder = Mockito.inOrder(umsMemberDao, memberMapper);
        inOrder.verify(umsMemberDao).addIntegrationAndGrowth(MEMBER_ID, 0, 20); // 成长值入账在先（原子 SQL）
        inOrder.verify(memberMapper).updateByPrimaryKeySelective(any(UmsMember.class)); // 等级在后

        List<UmsMember> updates = capturedUpdates();
        assertThat(updates).as("入账已改走 dao ⇒ mapper 上只剩等级这一笔").hasSize(1);
        assertThat(updates.get(0).getMemberLevelId()).as("这笔记等级升黄金").isEqualTo(GOLD.getId());
    }

    @Test
    @DisplayName("批221 判据②（阳性对照）：500 +10 ⇒ 510 够不着 1000 ⇒ 只写入账、等级一笔都不动")
    void belowThresholdDoesNotPromote() {
        member.setGrowth(500);

        service.addIntegrationAndGrowth(MEMBER_ID, 0, 10,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升单测夹具入账");

        Mockito.verify(umsMemberDao).addIntegrationAndGrowth(MEMBER_ID, 0, 10);
        Mockito.verify(memberMapper, Mockito.never()).updateByPrimaryKeySelective(any(UmsMember.class));
        assertThat(member.getGrowth()).as("替身按真 SQL 语义更新了成长值 ⇒ 入账那笔真发生").isEqualTo(510);
    }

    @Test
    @DisplayName("批221 判据③（只升不降）：白金会员成长值 100 入账后仍是白金（可达最高档=普通 ⇒ 不降档）")
    void neverDemotes() {
        member.setMemberLevelId(PLATINUM.getId());
        member.setGrowth(100);

        service.addIntegrationAndGrowth(MEMBER_ID, 0, 10,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升单测夹具入账");

        Mockito.verify(umsMemberDao).addIntegrationAndGrowth(MEMBER_ID, 0, 10);
        Mockito.verify(memberMapper, Mockito.never()).updateByPrimaryKeySelective(any(UmsMember.class));
    }

    @Test
    @DisplayName("批221 判据④：已是最高档（钻石）再入账 ⇒ 没有更高档可升，等级一笔不写")
    void topLevelStaysUntouched() {
        member.setMemberLevelId(DIAMOND.getId());
        member.setGrowth(14000);

        service.addIntegrationAndGrowth(MEMBER_ID, 0, 1100,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升单测夹具入账");

        Mockito.verify(umsMemberDao).addIntegrationAndGrowth(MEMBER_ID, 0, 1100);
        Mockito.verify(memberMapper, Mockito.never()).updateByPrimaryKeySelective(any(UmsMember.class));
        assertThat(member.getGrowth()).isEqualTo(15100);
    }

    @Test
    @DisplayName("批221 判据⑤：14900 +200 ⇒ 15100 直接跳到钻石（跳档合法）+ 钉选档 SQL 形状")
    void jumpPromotionAndSqlShape() {
        member.setGrowth(14900);

        service.addIntegrationAndGrowth(MEMBER_ID, 0, 200,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升单测夹具入账");

        Mockito.verify(umsMemberDao).addIntegrationAndGrowth(MEMBER_ID, 0, 200);
        List<UmsMember> updates = capturedUpdates();
        assertThat(updates).as("入账走 dao ⇒ mapper 上只剩等级这一笔").hasSize(1);
        assertThat(updates.get(0).getMemberLevelId()).as("够得着的最高档 = 钻石").isEqualTo(DIAMOND.getId());

        ArgumentCaptor<UmsMemberLevelExample> exCaptor = ArgumentCaptor.forClass(UmsMemberLevelExample.class);
        verify(memberLevelMapper).selectByExample(exCaptor.capture());
        UmsMemberLevelExample ex = exCaptor.getValue();
        assertThat(ex.getOrderByClause()).as("降序取第一 = 最高档").isEqualTo("growth_point desc");
        List<UmsMemberLevelExample.Criterion> criteria = ex.getOredCriteria().get(0).getCriteria();
        assertThat(criteria).hasSize(1);
        assertThat(criteria.get(0).getCondition()).isEqualTo("growth_point <=");
        assertThat(criteria.get(0).getValue()).isEqualTo(15100);
    }
}
