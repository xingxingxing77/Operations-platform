package com.dev.mall.portal.it;

import com.dev.mall.mapper.UmsMemberLevelMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.portal.member.dao.UmsMemberDao;
import com.dev.mall.portal.member.service.UmsMemberCacheService;
import com.dev.mall.portal.member.service.impl.UmsMemberServiceImpl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会员等级晋升的真实数据库验证（真 MySQL + 真 mapper + 真实 {@code ums_member_level} 种子档）。
 *
 * <p>单元测试 {@code MemberLevelPromotionTest} 里的档位是 mock 桩；这里验证的是库中那四行种子档
 * （1=黄金 1000 / 2=白金 5000 / 3=钻石 15000 / 4=普通 1，且 4 为 default_status=1）
 * 能真实驱动出正确晋升。顺带覆盖"selective 更新只写 member_level_id、不碰其他列"这一写入形状
 * ——由 growth 值保持逐字不变来证明。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class MemberLevelPromotionIT {

    /** 初始成长值 990，+20 后为 1010，跨过黄金门槛（1000）。 */
    private static final long M_CROSS = 9563701L;
    /** 初始成长值 500，+10 后为 510，够不着黄金门槛，应留在普通档。 */
    private static final long M_BELOW = 9563702L;
    /** 白金档但成长值只有 100：验证等级只升不降，不会被降回普通。 */
    private static final long M_HIGHER = 9563703L;

    private static final String MEMBER_IDS = M_CROSS + "," + M_BELOW + "," + M_HIGHER;

    @Autowired
    private UmsMemberMapper memberMapper;
    @Autowired
    private UmsMemberLevelMapper memberLevelMapper;
    @Autowired
    private UmsMemberDao umsMemberDao;   // 服务新增的注入点：手工组装 service 时必须一并注入，否则运行时 NPE

    private UmsMemberServiceImpl service;

    @BeforeEach
    void install() {
        service = new UmsMemberServiceImpl();
        ReflectionTestUtils.setField(service, "memberMapper", memberMapper);
        ReflectionTestUtils.setField(service, "memberLevelMapper", memberLevelMapper);
        ReflectionTestUtils.setField(service, "umsMemberDao", umsMemberDao);
        ReflectionTestUtils.setField(service, "memberCacheService", Mockito.mock(UmsMemberCacheService.class));

        removeFixtures();
        MallMysqlContainer.update(
                memberInsert(M_CROSS, 4L, 990),
                memberInsert(M_BELOW, 4L, 500),
                memberInsert(M_HIGHER, 2L, 100));
        // 夹具自检：确认会员行已插入、且等级表四行种子档齐全（等级表被清空 ⇒ 晋升链路无从谈起）
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM ums_member WHERE id IN (" + MEMBER_IDS + ")")).isEqualTo(3L);
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM ums_member_level")).isEqualTo(4L);
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id IN (" + MEMBER_IDS + ")");
    }

    private static String memberInsert(long id, Long levelId, int growth) {
        return "INSERT INTO ums_member (id, member_level_id, username, password, phone, status, integration, growth)"
                + " VALUES (" + id + ", " + levelId + ", 'it-b221-" + id + "', 'x', NULL, 1, 0, " + growth + ")";
    }

    private long levelOf(long memberId) {
        return MallMysqlContainer.scalarLong("SELECT member_level_id FROM ums_member WHERE id = " + memberId);
    }

    private long growthOf(long memberId) {
        return MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + memberId);
    }

    @Test
    @DisplayName("批221 判据⑥（真库）：990+20 跨过 1000 ⇒ 库里 member_level_id 由 4 升到 1（黄金）")
    void crossingThresholdPromotesInRealDb() {
        service.addIntegrationAndGrowth(M_CROSS, 0, 20,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升 IT 夹具入账（纯成长值）");

        assertThat(growthOf(M_CROSS)).as("入账那笔照旧").isEqualTo(1010);
        assertThat(levelOf(M_CROSS)).as("真种子档驱动出的晋升").isEqualTo(1L);
    }

    @Test
    @DisplayName("批221 判据⑦（真库阳性对照）：500+10 ⇒ 成长值动了、等级不动（还够不着 1000）")
    void belowThresholdStaysInRealDb() {
        service.addIntegrationAndGrowth(M_BELOW, 0, 10,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升 IT 夹具入账（纯成长值）");

        assertThat(growthOf(M_BELOW)).isEqualTo(510);
        assertThat(levelOf(M_BELOW)).isEqualTo(4L);
    }

    @Test
    @DisplayName("批221 判据⑧（真库，只升不降）：白金会员（成长值 100）入账 ⇒ 等级仍是 2，不被降回普通")
    void higherLevelIsNeverDemotedInRealDb() {
        service.addIntegrationAndGrowth(M_HIGHER, 0, 10,
                IntegrationChangeSource.SHOPPING, "批221 等级晋升 IT 夹具入账（纯成长值）");

        assertThat(growthOf(M_HIGHER)).isEqualTo(110);
        assertThat(levelOf(M_HIGHER)).as("降档属行为变更 ⇒ ⛔ 不做").isEqualTo(2L);
    }
}
