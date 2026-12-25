package com.dev.mall.portal.it;

import com.dev.mall.model.SmsCoupon;
import com.dev.mall.portal.marketing.service.UmsMemberCouponService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 券包读口 {@code getCouponList} 对 {@code start_time IS NULL} 的容忍（真实 MySQL + 真实 MyBatis 映射 + 真实服务）。
 *
 * <p>缺陷形态：{@code sms_coupon.start_time} 列可空、建券路径可留空，而读口 SQL 写的是
 * {@code AND NOW() > c.start_time} —— NULL 参与比较不成立 ⇒ 这张券在会员券包三个分组里
 * 永远看不见；可结算候选券走另一条读口（{@code getDetailList}）压根不判 start_time ⇒ 同一张券两处结论相反。
 *
 * <p>本类验证的是 SQL 语义本身（mock 测不到 XML 里的 WHERE）：五种夹具券形状逐一验证
 * 「进不进 list(useStatus=0)」；每条「被挡住」的断言都配上改属性后必须重新出现的反向对照。
 * 夹具走 9563xxx 段，不碰种子 27~31/39 与 CouponGuardIT 的 950 段。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class MemberCouponListSqlIT {

    private static final long MEMBER_A = 9563301L;
    private static final long MEMBER_B = 9563302L;

    /** start_time=NULL、end_time 远期 ⇒ 修复前不可见，修复后必须出现在未使用组。 */
    private static final long C_NULL_START = 9563101L;
    /** 正常在售券 ⇒ 对照组：证明这套夹具与查询本身能把行读出来。 */
    private static final long C_NORMAL = 9563102L;
    /** start_time 在未来 ⇒ 必须不出现（证明 `NOW() > start_time` 那半对真值照旧在挡）。 */
    private static final long C_FUTURE_START = 9563103L;
    /** end_time 已过 ⇒ 必须不出现（证明 end_time 那半没被碰坏）。 */
    private static final long C_EXPIRED_END = 9563104L;
    /** 他人（MEMBER_B）名下的 NULL-start 券 ⇒ MEMBER_A 的列表里必须没有（member_id 过滤规则不变）。 */
    private static final long C_OTHER_MEMBER = 9563105L;

    private static final long H_NULL_START = 9563201L;
    private static final long H_NORMAL = 9563202L;
    private static final long H_FUTURE_START = 9563203L;
    private static final long H_EXPIRED_END = 9563204L;
    private static final long H_OTHER_MEMBER = 9563205L;

    private static final List<Long> ALL_COUPONS =
            List.of(C_NULL_START, C_NORMAL, C_FUTURE_START, C_EXPIRED_END, C_OTHER_MEMBER);
    private static final List<Long> ALL_HISTORY =
            List.of(H_NULL_START, H_NORMAL, H_FUTURE_START, H_EXPIRED_END, H_OTHER_MEMBER);

    @Autowired
    private UmsMemberCouponService memberCouponService;
    @Autowired
    private GuardSqlTestConfig.ItMember itMember;

    private static String inList(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    /** 三段时间窗交给 MySQL 的 NOW() 计算，避免容器时钟与本机时钟差造成假阴性（与 CouponGuardIT 同一做法）。 */
    private static String past() {
        return "DATE_SUB(NOW(), INTERVAL 1 DAY)";
    }

    private static String future() {
        return "DATE_ADD(NOW(), INTERVAL 1 DAY)";
    }

    private static String couponInsert(long id, String name, String startTimeSql, String endTimeSql) {
        return "INSERT INTO sms_coupon (id, type, name, amount, min_point, per_limit, count,"
                + " start_time, end_time, use_type)"
                + " VALUES (" + id + ", 0, '" + name + "', 10.00, 0.00, 5, 100,"
                + " " + startTimeSql + ", " + endTimeSql + ", 0)";
    }

    private static String historyInsert(long id, long couponId, long memberId) {
        return "INSERT INTO sms_coupon_history (id, coupon_id, member_id, coupon_code, get_type, create_time, use_status)"
                + " VALUES (" + id + ", " + couponId + ", " + memberId + ", 'IT-B220-" + id + "', 1, NOW(), 0)";
    }

    @BeforeEach
    void seedFixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                couponInsert(C_NULL_START, "IT-B220 空开始券", "NULL", future()),
                couponInsert(C_NORMAL, "IT-B220 正常券", past(), future()),
                couponInsert(C_FUTURE_START, "IT-B220 未来开始券", future(), "DATE_ADD(NOW(), INTERVAL 2 DAY)"),
                couponInsert(C_EXPIRED_END, "IT-B220 已结束券", "DATE_SUB(NOW(), INTERVAL 2 DAY)", past()),
                couponInsert(C_OTHER_MEMBER, "IT-B220 他人空开始券", "NULL", future()),
                historyInsert(H_NULL_START, C_NULL_START, MEMBER_A),
                historyInsert(H_NORMAL, C_NORMAL, MEMBER_A),
                historyInsert(H_FUTURE_START, C_FUTURE_START, MEMBER_A),
                historyInsert(H_EXPIRED_END, C_EXPIRED_END, MEMBER_A),
                historyInsert(H_OTHER_MEMBER, C_OTHER_MEMBER, MEMBER_B));
        // 夹具自证（少一行 ⇒ 后面每条「不在列表」都可能只是因为这行没插进去）
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE id IN (" + inList(ALL_HISTORY) + ")")).isEqualTo(5L);
        itMember.use(MEMBER_A, "it_b220");
    }

    @AfterEach
    void removeFixtures() {
        // 先删历史再删券（与 CouponGuardIT 同序；按 id 删净并回读）
        MallMysqlContainer.update(
                "DELETE FROM sms_coupon_history WHERE id IN (" + inList(ALL_HISTORY) + ")",
                "DELETE FROM sms_coupon WHERE id IN (" + inList(ALL_COUPONS) + ")");
        itMember.clear();
    }

    private Set<Long> myCouponIds(int useStatus) {
        List<SmsCoupon> rows = memberCouponService.list(useStatus);
        return rows.stream().map(SmsCoupon::getId).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("批220 判据①（P-40 本体）：start_time=NULL 的券必须出现在未使用组（改前不可见）")
    void nullStartCouponIsVisible() {
        assertThat(myCouponIds(0)).as("NULL 开始 = 没设开始 ⇒ 视为已开始，与结算候选口径一致")
                .contains(C_NULL_START);
    }

    @Test
    @DisplayName("批220 判据②（阳性对照）：正常券在组里 —— 证明夹具与查询本身能把行读出来")
    void normalCouponIsVisibleAsControl() {
        assertThat(myCouponIds(0)).contains(C_NORMAL);
    }

    @Test
    @DisplayName("批220 判据③（反向对照）：未来开始券被挡；把 start_time 改回过去 ⇒ 必须重新出现")
    void futureStartIsBlockedAndReappearsWhenFlipped() {
        assertThat(myCouponIds(0)).doesNotContain(C_FUTURE_START);

        MallMysqlContainer.update("UPDATE sms_coupon SET start_time = " + past() + " WHERE id = " + C_FUTURE_START);

        assertThat(myCouponIds(0)).as("同一行只动 start_time 就出现了 ⇒ 刚才挡它的确实是这一条")
                .contains(C_FUTURE_START);
    }

    @Test
    @DisplayName("批220 判据④：已结束券被挡（end_time 那半没被碰坏）+ 他人券不进我的列表")
    void expiredAndOtherMemberRowsStayOut() {
        Set<Long> mine = myCouponIds(0);
        assertThat(mine).doesNotContain(C_EXPIRED_END);
        assertThat(mine).doesNotContain(C_OTHER_MEMBER);
    }
}
