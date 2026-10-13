package com.dev.mall.portal.it;

import com.dev.mall.portal.seckill.SeckillCancelMessage;
import com.dev.mall.portal.seckill.SeckillDao;
import com.dev.mall.portal.seckill.dto.SeckillPurchase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 秒杀链路的**数据库侧**闸门进回归网（队列 Q5 步骤 3 的地基）。
 *
 * B3 那句「`lockSeckillStock` 的 {@code AND stock - lock_stock >= #{count}} 是全场唯一有实测样板的守卫写法，
 * 而样板本身在秒杀侧也没进单测」就是这一张网欠的账。除库存守卫外，这里还钉住四件只有黑盒读数的东西：
 * {@code releaseSeckillStock} 的重复释放守卫（portal 普通侧**没有**这道闸，秒杀侧有，别被照抄掉）、
 * {@code cancelSeckillOrder} 的 status CAS、{@code markCancelled} 的消费端幂等、
 * 以及两张唯一键（限购兜底 + 幂等键去重）—— H 用例「取消后再抢被拒」的原真因就在限购唯一键上。
 * 🔴 2026-09-23 批18（`T-19` 甲档）：限购键换成含虚拟生成列 {@code active_flag} 的
 * {@code uk_member_session_product_active}，**只放开了「超时取消」那一支**（取消行在 active_flag 上为 NULL，互不冲突）；
 * 仍占位的行（在途/已付/会员主动取消）照旧挡 —— 两半都有断言，别只读一半。
 *
 * 🔴 本类**不碰 Redis 与场次额度**：秒杀活动额度无人看守（B3 查出）与额度 CAS 都在用户手上，
 * 把它们测成「已防」就是自欺。用例只覆盖 {@code SeckillDao.xml} 里能独立成立的 SQL 语义。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class SeckillGuardIT {

    @Autowired
    private SeckillDao seckillDao;

    private long nextId = 980_000L;
    private final List<Long> createdSkuIds = new ArrayList<>();
    private final List<Long> createdOrderIds = new ArrayList<>();
    private final List<Long> createdPurchaseIds = new ArrayList<>();
    private long lastSessionId = 989_000L;

    @AfterEach
    void removeFixtures() {
        if (!createdPurchaseIds.isEmpty()) {
            MallMysqlContainer.update("DELETE FROM oms_seckill_purchase WHERE id IN (" + idList(createdPurchaseIds) + ")");
            createdPurchaseIds.clear();
        }
        if (!createdOrderIds.isEmpty()) {
            MallMysqlContainer.update("DELETE FROM oms_order WHERE id IN (" + idList(createdOrderIds) + ")");
            createdOrderIds.clear();
        }
        if (!createdSkuIds.isEmpty()) {
            MallMysqlContainer.update("DELETE FROM pms_sku_stock WHERE id IN (" + idList(createdSkuIds) + ")");
            createdSkuIds.clear();
        }
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM pms_sku_stock WHERE id >= 980000"))
                .as("夹具 SKU 未删净").isZero();
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order WHERE id >= 980000"))
                .as("夹具订单未删净").isZero();
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_seckill_purchase WHERE id >= 980000 OR session_id = " + lastSessionId))
                .as("夹具购买记录未删净（会污染 countOccupied）").isZero();
    }

    /** 可售量 = stock - lock_stock：20 个线程各抢 1 件，只有 5 件可卖就恰好 5 个拿到，且不写负数。连跑 3 轮 */
    @Test
    void lockSeckillStockStopsAtSellableQuantity() throws Exception {
        for (int round = 1; round <= 3; round++) {
            long skuId = newSku(5, 0);
            List<Integer> affected = lockTogether(skuId, 20, 1);

            assertThat(affected.stream().filter(rows -> rows == 1).count())
                    .as("第 %d 轮：20 个并发里恰好 5 个抢到", round).isEqualTo(5);
            assertThat(affected).as("第 %d 轮：20 个线程都要有返回", round).hasSize(20);
            assertThat(affected.stream().mapToInt(Integer::intValue).sum())
                    .as("第 %d 轮：行数总和只能等于成功件数", round).isEqualTo(5);
            assertThat(scalar("SELECT stock FROM pms_sku_stock WHERE id = " + skuId))
                    .as("第 %d 轮：锁定阶段不动 stock", round).isEqualTo(5);
            assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + skuId))
                    .as("第 %d 轮：lock_stock 等于成功件数", round).isEqualTo(5);
        }
    }

    /** 守卫是 {@code >=}：剩余正好等于件数要放行，差一件要 0 行且不留部分扣减 */
    @Test
    void lockSeckillStockGuardComparesSellableQuantityInclusively() {
        long exact = newSku(10, 7);
        assertThat(seckillDao.lockSeckillStock(exact, 3)).as("剩 3 买 3 要放行").isEqualTo(1);
        assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + exact)).isEqualTo(10);
        assertThat(seckillDao.lockSeckillStock(exact, 1)).as("已锁满，第 4 件 0 行").isZero();

        long oneShort = newSku(10, 7);
        assertThat(seckillDao.lockSeckillStock(oneShort, 4)).as("剩 3 买 4 要 0 行").isZero();
        assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + oneShort))
                .as("0 行时不能留下部分扣减").isEqualTo(7);
    }

    /**
     * 释放侧的守卫在**秒杀这条**是有的：{@code AND lock_stock >= #{count}} ⇒ 重复释放第二次拿 0 行，
     * 不会像 portal 普通侧的 {@code releaseSkuStockLock} 那样把 lock_stock 静默写成负数（那条 B4 有意未改）。
     */
    @Test
    void releaseSeckillStockRefusesToUnlockMoreThanHeld() {
        long skuId = newSku(10, 4);
        assertThat(seckillDao.releaseSeckillStock(skuId, 2)).isEqualTo(1);
        assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + skuId)).isEqualTo(2);
        assertThat(seckillDao.releaseSeckillStock(skuId, 2)).as("把剩下的 2 件释放完").isEqualTo(1);
        assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + skuId)).isZero();
        assertThat(seckillDao.releaseSeckillStock(skuId, 2)).as("第 3 次是重复释放，必须 0 行").isZero();
        assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + skuId))
                .as("重复释放不能把 lock_stock 写成负数").isZero();
    }

    /** 条件关闭：只有仍是待付款（status=0）的单会被关掉；已付单与重复取消都是 0 行 */
    @Test
    void cancelSeckillOrderOnlyClosesStillPendingOrders() {
        long pending = newOrder(0, 1);
        long paid = newOrder(1, 1);
        assertThat(seckillDao.cancelSeckillOrder(pending)).as("待付款单可以关").isEqualTo(1);
        assertThat(statusOf(pending)).isEqualTo(4);
        assertThat(seckillDao.cancelSeckillOrder(pending)).as("重复取消 0 行").isZero();
        assertThat(seckillDao.cancelSeckillOrder(paid)).as("已付单不能被关掉").isZero();
        assertThat(statusOf(paid)).as("已付单状态必须原样").isEqualTo(1);
    }

    /** 消费端幂等闸门：同一个 (member, idempotencyKey) 只有第一次能把 cancelled 从 0 改成 1 */
    @Test
    void markCancelledIsIdempotentPerMessageKey() {
        SeckillPurchase purchase = newPurchase(9_801L, 9_802L, "IT-IDEM-1");
        assertThat(purchase.getId()).as("insertPurchase 的 useGeneratedKeys 要回填主键").isNotNull();
        assertThat(seckillDao.markCancelled(9_801L, "IT-IDEM-1")).isEqualTo(1);
        assertThat(seckillDao.markCancelled(9_801L, "IT-IDEM-1")).as("重复投递必须 0 行，否则库存被回补两次").isZero();
        assertThat(seckillDao.markCancelled(9_801L, "IT-IDEM-NOT-EXIST")).isZero();
    }

    /** 已占用件数必须排除已取消的 —— 否则与消费端的库存回补重复扣减（G 用例的 DB 前提） */
    @Test
    void countOccupiedExcludesCancelledPurchases() {
        SeckillPurchase kept = newPurchase(9_811L, 9_812L, "IT-OCC-1");
        SeckillPurchase cancelled = newPurchase(9_813L, 9_812L, "IT-OCC-2");
        assertThat(seckillDao.countOccupied(lastSessionId, 9_812L)).isEqualTo(2);
        assertThat(seckillDao.markCancelled(cancelled.getMemberId(), cancelled.getIdempotencyKey())).isEqualTo(1);
        assertThat(seckillDao.countOccupied(lastSessionId, 9_812L))
                .as("取消掉的那 1 件不再算占用").isEqualTo(1);
        assertThat(seckillDao.countOccupied(lastSessionId, 9_999_999L)).as("没买过的商品占用为 0").isZero();
    }

    /**
     * 两张唯一键就是限购与去重的 DB 兜底：(member,session,product[,active_flag]) 一行、(member,idempotency_key) 一行。
     * 🔴 2026-09-23 批18 **翻面**（`T-19` 甲档 DDL 落地后）：取消过的那一行不再占位 ⇒ 同键可以再插；
     * 翻面之前这里断的是「取消后重抢仍被拒」，那是旧口径（本场资格永久用掉）。
     * 🔴 2026-10-13 批348 **再翻面**：幂等键从全表唯一改成**绑会员** —— 旧格那条「换人换商品也不行」断的正是
     * E 段那条缺陷（跨账号共用一枚键值互相去重）；现改为换人 ⇒ **插得进**，改前这里必红。
     */
    @Test
    void uniqueKeysBackstopDuplicatePurchaseAndIdempotency() {
        SeckillPurchase first = newPurchase(9_821L, 9_822L, "IT-UQ-1");
        assertThatThrownBy(() -> newPurchaseOf(9_821L, 9_822L, "IT-UQ-2"))
                .as("同一会员同场次同商品再插一条要被限购键挡住")
                .isInstanceOf(DuplicateKeyException.class);
        SeckillPurchase other = newPurchase(9_823L, 9_824L, first.getIdempotencyKey());
        assertThat(other.getId()).as("批348：同一枚键值换到别的会员名下必须插得进（跨账号不再互相去重）").isNotNull();

        assertThat(seckillDao.markCancelled(9_821L, "IT-UQ-1")).isEqualTo(1);
        SeckillPurchase rebought = newPurchase(9_821L, 9_822L, "IT-UQ-3");
        assertThat(rebought.getId()).as("超时取消过的行不再占位 ⇒ 同键必须插得进来（甲档放开的正是这一支）").isNotNull();
        assertThatThrownBy(() -> newPurchaseOf(9_821L, 9_822L, "IT-UQ-4"))
                .as("放开的是「取消过的行」，不是「可以无限重买」：仍占位的那一行照样挡")
                .isInstanceOf(DuplicateKeyException.class);
    }

    /**
     * 批348：`markCancelled` 必须按 (member_id, idempotency_key) 定位 —— 唯一键绑会员后跨账号可以共用键值，
     * 只按键改会把别人那行一起置成 cancelled=1（占用被凭空释放、重买空间跟着出现）。
     * 阳性对照：两人同键各一行都插得进；改 A 不碰 B；重投 A 0 行；B 的行仍需单独取消。
     */
    @Test
    void markCancelledIsScopedToItsOwnMember() {
        SeckillPurchase a = newPurchase(9_871L, 9_872L, "IT-MS-1");
        SeckillPurchase b = newPurchase(9_881L, 9_882L, "IT-MS-1");
        assertThat(a.getId()).isNotNull();
        assertThat(b.getId()).as("同键两行分属两个会员，都要插得进").isNotNull();

        assertThat(seckillDao.markCancelled(9_871L, "IT-MS-1")).as("只命中 A 那一行").isEqualTo(1);
        assertThat(scalar("SELECT cancelled FROM oms_seckill_purchase WHERE id = " + b.getId()))
                .as("B 的行一个字节都不能动（改回按键定位这一格会红成 2 行被改）").isZero();
        assertThat(seckillDao.markCancelled(9_871L, "IT-MS-1")).as("重投 A 0 行").isZero();
        assertThat(seckillDao.markCancelled(9_881L, "IT-MS-1")).as("B 的行仍需单独取消").isEqualTo(1);
    }

    /**
     * `T-19` 甲档判据①的库侧：**超时取消**放开重买，**仍占位的行**照旧挡。
     * 🔴 两半都要有 —— 只断「超时取消能重买」等于没测「别的路没被顺手放开」；
     * 会员主动取消走 {@code OmsPortalOrderServiceImpl.cancelOrder}，**根本不碰购买记录** ⇒ 它落在「仍占位」那一半。
     */
    @Test
    void timeoutCancelFreesRebuySlotWhileStillActiveRowKeepsBlocking() {
        newPurchase(9_851L, 9_852L, "IT-T19-A");
        assertThat(seckillDao.selectPurchase(9_851L, lastSessionId, 9_852L).getIdempotencyKey())
                .as("在途（cancelled=0）就是占位行：selectPurchase 只认活跃行").isEqualTo("IT-T19-A");
        assertThatThrownBy(() -> newPurchaseOf(9_851L, 9_852L, "IT-T19-B"))
                .as("没取消时重抢仍被限购键挡住").isInstanceOf(DuplicateKeyException.class);

        assertThat(seckillDao.markCancelled(9_851L, "IT-T19-A")).isEqualTo(1);
        assertThat(seckillDao.selectPurchase(9_851L, lastSessionId, 9_852L))
                .as("超时取消之后没有活跃占位行 ⇒ 抢购入口据此放行（甲档的服务侧半边）").isNull();
        SeckillPurchase again = newPurchase(9_851L, 9_852L, "IT-T19-B");
        assertThat(again.getId()).isNotNull();
        assertThat(seckillDao.selectPurchase(9_851L, lastSessionId, 9_852L).getIdempotencyKey())
                .as("重买之后的活跃行是新那一条").isEqualTo("IT-T19-B");
        assertThat(scalar("SELECT COUNT(*) FROM oms_seckill_purchase WHERE member_id = 9851 AND cancelled = 1"))
                .as("旧行还在库里（cancelled=1），只是不再占位 —— 是放开不是抹掉").isEqualTo(1);
    }

    /**
     * `T-19` 甲档判据②（设计稿 §6.2）：抢→超时取消 走两轮，第三次仍要能抢。
     * 🔴 这条专杀「把 {@code cancelled} 直接塞进唯一键」那个错方案：那样第二条取消行会撞 {@code (…,1)}，本步必红。
     */
    @Test
    void twoTimeoutCancelsThenRebuyStillSucceeds() {
        newPurchase(9_861L, 9_862L, "IT-T19-C1");
        assertThat(seckillDao.markCancelled(9_861L, "IT-T19-C1")).isEqualTo(1);
        newPurchase(9_861L, 9_862L, "IT-T19-C2");
        assertThat(seckillDao.markCancelled(9_861L, "IT-T19-C2")).isEqualTo(1);

        SeckillPurchase third = newPurchase(9_861L, 9_862L, "IT-T19-C3");
        assertThat(third.getId()).as("两条取消行在唯一键里都是 NULL，彼此不冲突 ⇒ 第三次仍能抢").isNotNull();
        assertThat(scalar("SELECT COUNT(*) FROM oms_seckill_purchase WHERE member_id = 9861"))
                .as("三行都在（两条已取消 + 一条活跃）").isEqualTo(3);
        assertThat(seckillDao.countOccupied(lastSessionId, 9_862L))
                .as("已占用只算活跃那一条").isEqualTo(1);
    }

    /** 兜底扫描的时间窗：只有超过 overtime 且仍未付的秒杀单才会被挑出来（消息丢了也不漏单的前提） */
    @Test
    void selectUnpaidExpiredPicksOnlyExpiredPendingSeckillOrders() {
        long expired = newOrder(0, 1, "DATE_SUB(NOW(), INTERVAL 20 MINUTE)");
        long fresh = newOrder(0, 1, "NOW()");
        long paidButOld = newOrder(1, 1, "DATE_SUB(NOW(), INTERVAL 20 MINUTE)");
        newPurchaseWithOrder(9_831L, 9_832L, "IT-SWEEP-1", expired);
        newPurchaseWithOrder(9_833L, 9_834L, "IT-SWEEP-2", fresh);
        newPurchaseWithOrder(9_835L, 9_836L, "IT-SWEEP-3", paidButOld);

        List<Long> picked = seckillDao.selectUnpaidExpired(15 * 60 * 1000L).stream()
                .map(SeckillCancelMessage::getOrderId).toList();

        assertThat(picked).as("前推 20 分钟仍未付的秒杀单必须被扫到").contains(expired);
        assertThat(picked).as("刚创建的不能算超时（阳性对照）").doesNotContain(fresh);
        assertThat(picked).as("已付款的不能当超时单取消").doesNotContain(paidButOld);
    }

    private List<Integer> lockTogether(long skuId, int threads, int count) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return seckillDao.lockSeckillStock(skuId, count);
                }));
            }
            List<Integer> affected = new ArrayList<>();
            for (Future<Integer> future : futures) {
                affected.add(future.get(60, TimeUnit.SECONDS));
            }
            return affected;
        } finally {
            pool.shutdownNow();
        }
    }

    private String idList(List<Long> ids) {
        return String.join(",", ids.stream().map(String::valueOf).toList());
    }

    private long newSku(int stock, int lockStock) {
        long id = nextId++;
        createdSkuIds.add(id);
        MallMysqlContainer.update("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                + " VALUES (" + id + ", 1, 'IT-SK-" + id + "', 1.90, " + stock + ", " + lockStock + ")");
        return id;
    }

    private long newOrder(int status, int orderType) {
        return newOrder(status, orderType, "NOW()");
    }

    private long newOrder(int status, int orderType, String createTime) {
        long id = nextId++;
        createdOrderIds.add(id);
        MallMysqlContainer.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, order_type,"
                + " pay_type, total_amount, pay_amount, receiver_name, receiver_phone)"
                + " VALUES (" + id + ", 9801, 'IT" + id + "', " + createTime + ", " + status + ", " + orderType
                + ", 0, 1.90, 1.90, 'it', '13800000000')");
        return id;
    }

    private SeckillPurchase newPurchase(long memberId, long productId, String idempotencyKey) {
        SeckillPurchase purchase = purchase(memberId, productId, idempotencyKey);
        seckillDao.insertPurchase(purchase);
        createdPurchaseIds.add(purchase.getId());
        return purchase;
    }

    /** 与 {@link #newPurchase} 的区别：不进删除清单，专门用来制造「该被唯一键拒掉」的第二次插入 */
    private void newPurchaseOf(long memberId, long productId, String idempotencyKey) {
        seckillDao.insertPurchase(purchase(memberId, productId, idempotencyKey));
    }

    private void newPurchaseWithOrder(long memberId, long productId, String idempotencyKey, long orderId) {
        SeckillPurchase purchase = purchase(memberId, productId, idempotencyKey);
        seckillDao.insertPurchase(purchase);
        createdPurchaseIds.add(purchase.getId());
        seckillDao.bindPurchaseOrder(purchase.getId(), orderId, "IT-ORDER-" + orderId);
    }

    private SeckillPurchase purchase(long memberId, long productId, String idempotencyKey) {
        SeckillPurchase purchase = new SeckillPurchase();
        purchase.setMemberId(memberId);
        purchase.setSessionId(lastSessionId);
        purchase.setProductId(productId);
        purchase.setProductSkuId(1L);
        purchase.setQuantity(1);
        purchase.setIdempotencyKey(idempotencyKey);
        purchase.setCancelled(0);
        return purchase;
    }

    private long statusOf(long orderId) {
        return scalar("SELECT status FROM oms_order WHERE id = " + orderId);
    }

    private long scalar(String sql) {
        return MallMysqlContainer.scalarLong(sql);
    }
}
