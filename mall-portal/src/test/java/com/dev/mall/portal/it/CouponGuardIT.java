package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.PortalCouponDao;
import com.dev.mall.portal.service.UmsMemberCouponService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BUG-B4 的 {@code T-27} 与 {@code T-27附带} 两条判据从黑盒读数固化成回归网（队列 Q5）。
 *
 * 统一步验 23:0x~23:17 拿到的读数是 curl 并发 + SQL 回读（{@code docs/security-review.md} §6），
 * 这里把同一形状搬进 JVM：真 MySQL（Testcontainers，独立库）+ 真 MyBatis 映射 + 真事务代理。
 * 被替换的只有「当前登录会员」的取数方式，见 {@link GuardSqlTestConfig} 的说明。
 *
 * 🔴 夹具一律用 95 万段的自增位，不碰种子券 27~31：那批行统一步验已确证 end_time 全在 2022/2023，
 * 拿它们做判据只会得到「时间窗挡住」的假阴性。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class CouponGuardIT {

    @Autowired
    private UmsMemberCouponService couponService;
    @Autowired
    private PortalCouponDao couponDao;
    @Autowired
    private GuardSqlTestConfig.ItMember itMember;

    private long nextCouponId = 950_000L;
    private final List<Long> createdCouponIds = new ArrayList<>();

    @AfterEach
    void removeFixtures() {
        itMember.clear();
        if (createdCouponIds.isEmpty()) {
            return;
        }
        String ids = String.join(",", createdCouponIds.stream().map(String::valueOf).toList());
        MallMysqlContainer.update(
                "DELETE FROM sms_coupon_history WHERE coupon_id IN (" + ids + ")",
                "DELETE FROM sms_coupon WHERE id IN (" + ids + ")");
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon WHERE id IN (" + ids + ")")).as("夹具券未删净").isZero();
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id IN (" + ids + ")")).as("夹具领取记录未删净").isZero();
        createdCouponIds.clear();
    }

    /**
     * decreaseCount 的四道闸门：余额 count&gt;0 与 enable/start/end 三段时间窗。
     * 三条「挡得住」的断言后面都紧跟一条同形状的阳性对照（窗口全过的券必须仍然放行），
     * 否则表达式写反了也会得到全 0 行的「绿」。
     */
    @Test
    void decreaseCountOnlyPassesCouponsWithinAllFourGates() {
        long soldOutThenClaimed = newCoupon(1, 10);
        assertThat(couponDao.decreaseCount(soldOutThenClaimed)).isEqualTo(1);
        assertThat(countOf(soldOutThenClaimed)).isZero();
        assertThat(receiveCountOf(soldOutThenClaimed)).isEqualTo(1);

        long empty = newCoupon(0, 10);
        long notEnabledYet = newCoupon(5, 10, future(), past(), future());
        long notStartedYet = newCoupon(5, 10, past(), future(), future());
        long expired = newCoupon(5, 10, past(), past(), past());
        assertThat(couponDao.decreaseCount(empty)).as("count=0 必须 0 行").isZero();
        assertThat(couponDao.decreaseCount(notEnabledYet)).as("enable_time 未到必须 0 行").isZero();
        assertThat(couponDao.decreaseCount(notStartedYet)).as("start_time 未到必须 0 行").isZero();
        assertThat(couponDao.decreaseCount(expired)).as("end_time 已过必须 0 行").isZero();
        assertThat(countOf(notEnabledYet)).as("被挡住的券余额不能被改动").isEqualTo(5);

        long control = newCoupon(5, 10);
        assertThat(couponDao.decreaseCount(control)).as("阳性对照：同形状的窗口内券要放行").isEqualTo(1);
        assertThat(countOf(control)).isEqualTo(4);
    }

    /** receive_count 是 COALESCE(...,0)+1：种子行里这一列大量为 NULL，写成 NULL+1 会一直算不出领取数 */
    @Test
    void decreaseCountTreatsNullReceiveCountAsZero() {
        long couponId = newCoupon(3, 10);
        MallMysqlContainer.update("UPDATE sms_coupon SET receive_count = NULL WHERE id = " + couponId);
        assertThat(couponDao.decreaseCount(couponId)).isEqualTo(1);
        assertThat(receiveCountOf(couponId)).isEqualTo(1);
    }


    /**
     * 批135（补批130 留下的 🟡）：P-35 注销回退那条 SQL 的**方向**以前只有源码对照，没有活体判据。
     *
     * <p>🔴 为什么单断"两列都变过"不够：方向写反（当年复核真抓到 {@code count} 被误写成 {@code -1}）时
     * 两列照样"变了"，只有<b>往返恒等</b>与<b>两者之和不变</b>能把它照出来 ——
     * 领取是 {@code count-1 / receive_count+1}，回退必须逐字抵消，
     * 任何一列方向错都会让 {@code count + receive_count} 之和移动 ±2。
     *
     * <p>这条不变量在 dev 活库上现证过（10-03 23:5x 复测，云机 {@code mall} 库，只读 SQL 见
     * {@code .qoder-tmp/b135-quota-live*.sql}）：{@code sms_coupon_history} 共 <b>18</b> 行、其中 <b>17</b> 行挂在现存 6 张券上，
     * <b>逐券</b> {@code receive_count == 该券的历史行数}（不等者 <b>0</b> 张），且 6 张券全部满足
     * {@code publish_count == count + receive_count}（不等者 <b>0</b> 张）；落在"所属券 {@code receive_count=0}"或
     * "{@code count=0}"上的历史行也是 <b>0</b> ⇒ 不存在"回退给已回收完的券凭空抬一格名额"的活账。
     * ⚠️ 唯一那 1 行游离（{@code id=65} 指向已不存在的券 {@code 38}）：注销它时那条回退 UPDATE 会命中 <b>0 行</b>、
     * 不报错也不写脏数据，正是 {@code WHERE id = #{couponId}} 这个形状决定的。
     * 下面那条<b>两列之和不变</b>的断言钉的是"领+退"这一对的<b>相对</b>不变量；⛔ 别拿它去比 {@code publish_count}——
     * 夹具的 {@code publish_count} 固定 100 而初值 {@code count=5 / receive_count=0}，与活库那种种子自洽行不同形。
     */
    @Test
    void cancelRollbackExactlyCancelsAClaimAndKeepsQuotaSumInvariant() {
        long couponId = newCoupon(5, 10);
        assertThat(countOf(couponId)).as("前置：初值要钉死，否则'回到原值'没有参照").isEqualTo(5);
        assertThat(receiveCountOf(couponId)).as("夹具的 receive_count 起点是 0").isZero();
        long sumBefore = countOf(couponId) + receiveCountOf(couponId);

        assertThat(couponDao.decreaseCount(couponId)).as("前置：领取要真扣一行").isEqualTo(1);
        assertThat(countOf(couponId)).as("领取 ⇒ count 是【减】").isEqualTo(4);
        assertThat(receiveCountOf(couponId)).as("领取 ⇒ receive_count 是【加】").isEqualTo(1);

        assertThat(couponDao.rollbackCountsOnHistoryDelete(couponId)).as("回退要真写一行").isEqualTo(1);
        // 🔴 往返恒等：写反的话这里落 3/2，而"两列都变过"那种断言会照样绿
        assertThat(countOf(couponId)).as("回退后 count 逐字回到初值（方向反了会差 2）").isEqualTo(5);
        assertThat(receiveCountOf(couponId)).as("回退后 receive_count 逐字回到初值").isZero();
        assertThat(countOf(couponId) + receiveCountOf(couponId))
                .as("名额总量不变：领一张再退一张 ⇒ ⛔ 既不多出一格、也不少掉一格").isEqualTo(sumBefore);
    }

    /**
     * 回退语句的两个边界：{@code GREATEST} 夹逼（不许出负）与 WHERE 守卫（两列都 0 的空行不写）。
     * 🔴 每条反向断言后面都跟一条同形状的阳性对照 —— 否则"0 行"这种结果
     * 既可能是守卫正确，也可能是守卫被写成恒假（本仓 §6 的"数到 0 是最像结论的假绿"）。
     */
    @Test
    void cancelRollbackClampsAtZeroAndSkipsRowsWithNothingToReturn() {
        // ① 夹逼：receive_count 起点就是 0（seed 行常见），回退时 ⛔ 不许写成 -1，而同一条语句里 count 仍 +1
        long zeroed = newCoupon(3, 10);
        assertThat(couponDao.rollbackCountsOnHistoryDelete(zeroed)).as("count>0 ⇒ 守卫放行").isEqualTo(1);
        assertThat(receiveCountOf(zeroed)).as("GREATEST 夹逼：出现 -1 就是脏数据").isZero();
        assertThat(countOf(zeroed)).as("同一条语句的 count 仍要归还一格").isEqualTo(4);

        // ② 两列都为 0 ⇒ 不写（写了就等于给回收完的券凭空抬出名额）
        long empty = newCoupon(0, 10);
        assertThat(couponDao.rollbackCountsOnHistoryDelete(empty)).as("两列都 0 ⇒ 0 行").isZero();
        assertThat(countOf(empty)).as("空行的 count 不许被抬成 1").isZero();

        // 阳性对照：count=0 但 receive_count=1 的券必须放行 ⇒ 上面那个"0 行"是守卫生效，不是恒假
        long soldOut = newCoupon(1, 10);
        assertThat(couponDao.decreaseCount(soldOut)).as("前置：领到售罄").isEqualTo(1);
        assertThat(countOf(soldOut)).as("前置：count 落 0").isZero();
        assertThat(couponDao.rollbackCountsOnHistoryDelete(soldOut)).as("receive_count>0 ⇒ 要放行").isEqualTo(1);
        assertThat(countOf(soldOut)).as("售罄券回退一格 ⇒ 重新可领").isEqualTo(1);
        assertThat(receiveCountOf(soldOut)).as("receive_count 回到 0 而不是 -1").isZero();
    }

    /**
     * insertHistoryIfQuotaLeft 的限领语义：per_limit=1/2/NULL 三档，外加「换个人还能领」的对照，
     * 防止派生表的 WHERE 被写成全局判定（那样 per_limit 就变成了整张券的总量）。
     */
    @Test
    void insertHistoryIfQuotaLeftEnforcesPerLimitPerMember() {
        long perOne = newCoupon(10, 1);
        assertThat(couponDao.insertHistoryIfQuotaLeft(perOne, 9_101L, "c1", "it-a", 1)).isEqualTo(1);
        assertThat(couponDao.insertHistoryIfQuotaLeft(perOne, 9_101L, "c2", "it-a", 1)).as("第 2 张要拒").isZero();
        assertThat(couponDao.insertHistoryIfQuotaLeft(perOne, 9_102L, "c3", "it-b", 1))
                .as("限领是每人一张，不是整张券一张").isEqualTo(1);

        long perTwo = newCoupon(10, 2);
        assertThat(couponDao.insertHistoryIfQuotaLeft(perTwo, 9_101L, "d1", "it-a", 2)).isEqualTo(1);
        assertThat(couponDao.insertHistoryIfQuotaLeft(perTwo, 9_101L, "d2", "it-a", 2)).isEqualTo(1);
        assertThat(couponDao.insertHistoryIfQuotaLeft(perTwo, 9_101L, "d3", "it-a", 2)).as("第 3 张要拒").isZero();

        long unlimited = newCoupon(10, null);
        assertThat(couponDao.insertHistoryIfQuotaLeft(unlimited, 9_101L, "e1", "it-a", null)).isEqualTo(1);
        assertThat(couponDao.insertHistoryIfQuotaLeft(unlimited, 9_101L, "e2", "it-a", null)).isEqualTo(1);
        assertThat(couponDao.insertHistoryIfQuotaLeft(unlimited, 9_101L, "e3", "it-a", null))
                .as("per_limit=NULL 是不限领，测成拒就是改错").isEqualTo(1);
    }

    /**
     * T-27 主体：只剩一个名额的券，两个会员并发各领一张 —— 恰好一人成功，count 落 0 且不为负。
     * 队列 Q5 的「并发类用例连续 3 次全绿」在这里是同一场景连跑 3 轮，整条 mvn 命令另跑 3 次。
     */
    @Test
    void concurrentClaimsNeverOversellTheLastCoupon() throws Exception {
        for (int round = 1; round <= 3; round++) {
            long couponId = newCoupon(1, 10);
            List<Outcome> outcomes = claimTogether(couponId, 9_201L, 9_202L);

            assertThat(successCount(outcomes)).as("第 %d 轮恰好 1 人成功", round).isEqualTo(1);
            assertThat(failureMessages(outcomes)).allMatch(message -> message.contains("已经领完"));
            assertThat(countOf(couponId)).as("第 %d 轮 count 要落 0 而不是负数", round).isZero();
            assertThat(receiveCountOf(couponId)).as("第 %d 轮 receive_count 只 +1", round).isEqualTo(1);
            assertThat(historyRows(couponId)).as("第 %d 轮只有赢家留 1 条领取记录", round).isEqualTo(1);
        }
    }

    /**
     * T-27附带 的机制断言：同一个人并发发两次 add()，两条 decreaseCount 当时都会 Updates:1
     * （统一步验的 portal DEBUG 日志实证过），把失败方那条扣减撤销掉靠的是 add() 上的 @Transactional。
     * 所以最终 count 必须是 10-1=9；写成 8 就是「回滚没生效、名额白丢」。
     */
    @Test
    void failedClaimRollsBackItsOwnQuotaDecrement() throws Exception {
        for (int round = 1; round <= 3; round++) {
            long couponId = newCoupon(10, 1);
            List<Outcome> outcomes = claimTogether(couponId, 9_301L, 9_301L);

            assertThat(successCount(outcomes)).as("第 %d 轮恰好 1 人成功", round).isEqualTo(1);
            assertThat(failureMessages(outcomes)).allMatch(message -> message.contains("您已经领取过该优惠券"));
            assertThat(countOf(couponId)).as("第 %d 轮：回滚成立才是 9，两条扣减都留下就是 8", round).isEqualTo(9);
            assertThat(receiveCountOf(couponId)).as("第 %d 轮 receive_count 不能虚增成 2", round).isEqualTo(1);
            assertThat(historyRows(couponId)).as("第 %d 轮该会员只有 1 行", round).isEqualTo(1);
        }
    }

    /**
     * per_limit=NULL 走 Service 时的顺序两领：统一步验判过 ③ 档，这里钉成回归（防止闸门被改成「非 1 即拒」）。
     * 这条同时是 {@code failedClaimRollsBackItsOwnQuotaDecrement} 的**阳性对照**：两次都提交的扣减
     * 确实会把 count 从 10 打到 8，所以下一条测出的 9 只可能是回滚撤销了失败方那次扣减，而不是「第二条根本没扣」。
     */
    @Test
    void unlimitedCouponAllowsTwoSequentialClaimsBySameMember() {
        long couponId = newCoupon(10, null);
        itMember.use(9_401L, "it-a");
        couponService.add(couponId);
        couponService.add(couponId);
        assertThat(countOf(couponId)).isEqualTo(8);
        assertThat(historyRows(couponId)).isEqualTo(2);
    }

    /** 两个线程同一瞬间进 add()，把行锁与派生表的竞争窗口压到最小 */
    private List<Outcome> claimTogether(long couponId, long... memberIds) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(memberIds.length);
        CyclicBarrier barrier = new CyclicBarrier(memberIds.length);
        List<Future<Outcome>> futures = new ArrayList<>();
        try {
            for (long memberId : memberIds) {
                futures.add(pool.submit(() -> {
                    itMember.use(memberId, "it-member-" + memberId);
                    barrier.await(30, TimeUnit.SECONDS);
                    try {
                        couponService.add(couponId);
                        return new Outcome(true, null);
                    } catch (RuntimeException e) {
                        return new Outcome(false, e.getMessage());
                    } finally {
                        itMember.clear();
                    }
                }));
            }
            List<Outcome> outcomes = new ArrayList<>();
            for (Future<Outcome> future : futures) {
                outcomes.add(future.get(60, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    private record Outcome(boolean success, String message) {
    }

    private long successCount(List<Outcome> outcomes) {
        return outcomes.stream().filter(Outcome::success).count();
    }

    private List<String> failureMessages(List<Outcome> outcomes) {
        return outcomes.stream().filter(outcome -> !outcome.success()).map(Outcome::message).toList();
    }

    private long newCoupon(int count, Integer perLimit) {
        return newCoupon(count, perLimit, past(), past(), future());
    }

    /** 三段时间窗交给 MySQL 的 NOW() 算，避免容器时钟与本机时钟差造成假阴性 */
    private long newCoupon(int count, Integer perLimit, String enableTime, String startTime, String endTime) {
        long id = nextCouponId++;
        createdCouponIds.add(id);
        MallMysqlContainer.update("INSERT INTO sms_coupon"
                + " (id, name, count, per_limit, publish_count, use_count, receive_count,"
                + "  enable_time, start_time, end_time, use_type, min_point, amount, code)"
                + " VALUES (" + id + ", 'it-coupon-" + id + "', " + count + ", "
                + (perLimit == null ? "NULL" : perLimit) + ", 100, 0, 0,"
                + " " + enableTime + ", " + startTime + ", " + endTime + ", 0, 0, 1, 'IT" + id + "')");
        return id;
    }

    private String past() {
        return "DATE_SUB(NOW(), INTERVAL 1 HOUR)";
    }

    private String future() {
        return "DATE_ADD(NOW(), INTERVAL 1 DAY)";
    }

    private long countOf(long couponId) {
        return MallMysqlContainer.scalarLong("SELECT `count` FROM sms_coupon WHERE id = " + couponId);
    }

    private long receiveCountOf(long couponId) {
        return MallMysqlContainer.scalarLong("SELECT receive_count FROM sms_coupon WHERE id = " + couponId);
    }

    private long historyRows(long couponId) {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id = " + couponId);
    }
}
