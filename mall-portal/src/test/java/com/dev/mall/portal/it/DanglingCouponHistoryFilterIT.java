package com.dev.mall.portal.it;

import com.dev.mall.portal.marketing.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.marketing.dto.SmsCouponHistoryDetail;
import com.dev.mall.portal.marketing.service.UmsMemberCouponService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 悬空券流水（领取历史行还在、券本体已被删）不得进入结算候选。使用真 MySQL + 真映射 + 真服务。
 *
 * <p>缺陷形态：运营在后台删掉一张已发出去的券后，会员的
 * {@code POST /order/generateConfirmOrder} 整页 HTTP 500（裸 Spring 错误体、不是 CommonResult）——
 * 原因是 {@code UmsMemberCouponServiceImpl.listCart} 对 LEFT JOIN 出的 null coupon 直接
 * {@code getCoupon().getUseType()}。实际触发样本：会员 1000040 名下两条悬空流水（998012/998013）。
 *
 * <p>修法 = 候选查询层排除（{@code AND c.id IS NOT NULL}，语义：券都没了就不是候选）——
 * 本类直接验证 SQL 语义本身（mock 测不到 XML），并正面覆盖原来的崩溃形状：listCart 不抛且好券照在。
 * 夹具数据固定用 9564xxx 段的主键，不碰种子数据与其它测试类的 ID 段。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class DanglingCouponHistoryFilterIT {

    private static final long MEMBER = 9564401L;
    private static final long GOOD_COUPON = 9564101L;
    /** 悬空历史行：coupon_id 指向一个不存在的券（= 券被删后的真实形状）。 */
    private static final long H_DANGLING = 9564201L;
    private static final long H_GOOD = 9564202L;
    private static final long MISSING_COUPON_ID = 999999999L;

    private static final String HISTORY_IDS = H_DANGLING + "," + H_GOOD;

    @Autowired
    private SmsCouponHistoryDao couponHistoryDao;
    @Autowired
    private UmsMemberCouponService memberCouponService;
    @Autowired
    private GuardSqlTestConfig.ItMember itMember;

    private static String couponInsert() {
        return "INSERT INTO sms_coupon (id, type, name, amount, min_point, per_limit, count,"
                + " start_time, end_time, use_type)"
                + " VALUES (" + GOOD_COUPON + ", 0, 'IT-B227 在册券', 10.00, 0.00, 5, 100,"
                + " DATE_SUB(NOW(), INTERVAL 1 DAY), DATE_ADD(NOW(), INTERVAL 1 DAY), 0)";
    }

    private static String historyInsert(long id, long couponId, int useStatus) {
        return "INSERT INTO sms_coupon_history (id, coupon_id, member_id, coupon_code, get_type, create_time, use_status)"
                + " VALUES (" + id + ", " + couponId + ", " + MEMBER + ", 'IT-B227-" + id + "', 1, NOW(), " + useStatus + ")";
    }

    @BeforeEach
    void seedFixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                couponInsert(),
                historyInsert(H_DANGLING, MISSING_COUPON_ID, 0),
                historyInsert(H_GOOD, GOOD_COUPON, 0));
        // 夹具自证（少一行 ⇒ 后面的"不含悬空行"可能只是因为这行没插进去）
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE id IN (" + HISTORY_IDS + ")")).isEqualTo(2L);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon WHERE id = " + GOOD_COUPON)).isEqualTo(1L);
        itMember.use(MEMBER, "it_b227");
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM sms_coupon_history WHERE id IN (" + HISTORY_IDS + ")",
                "DELETE FROM sms_coupon WHERE id = " + GOOD_COUPON);
        itMember.clear();
    }

    @Test
    @DisplayName("批227 判据①（P-41 本体）：悬空流水不进候选 —— getDetailList 只回在册券那条，coupon 非 null")
    void danglingHistoryRowIsExcluded() {
        List<SmsCouponHistoryDetail> rows = couponHistoryDao.getDetailList(MEMBER);

        assertThat(rows).extracting(SmsCouponHistoryDetail::getId).containsExactly(H_GOOD);
        assertThat(rows).allSatisfy(r -> assertThat(r.getCoupon()).as("改前这里会是 null ⇒ 下游 NPE").isNotNull());
    }

    @Test
    @DisplayName("批227 判据②（阳性对照）：在册券逐值读得回（夹具/查询没坏）—— id/面额/使用类型")
    void liveCouponStillReadsBack() {
        List<SmsCouponHistoryDetail> rows = couponHistoryDao.getDetailList(MEMBER);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getCoupon().getId()).isEqualTo(GOOD_COUPON);
        assertThat(rows.get(0).getCoupon().getAmount()).isEqualByComparingTo("10.00");
        assertThat(rows.get(0).getCoupon().getUseType()).isEqualTo(0);
    }

    @Test
    @DisplayName("批227 判据③（原崩溃形状正面覆盖）：listCart 不抛、好券在可用列表 —— 改前这里是 NPE (500)")
    void listCartNoLongerThrowsOnDanglingRow() {
        List<SmsCouponHistoryDetail> enable;
        try {
            enable = memberCouponService.listCart(new ArrayList<>(), 1);
        } catch (Exception e) {
            throw new AssertionError("改前这一发是 NPE ⇒ 结算页 500；现在不该再抛：" + e, e);
        }

        assertThat(enable.stream().map(SmsCouponHistoryDetail::getId).collect(Collectors.toList()))
                .as("无门槛在册券（use_type=0）应进可用列表，且整条链不再 NPE")
                .containsExactly(H_GOOD);
    }
}
