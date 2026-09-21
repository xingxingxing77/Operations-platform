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
 * 以及两张唯一键（限购兜底 + 幂等键去重）—— H 用例「取消后再抢被拒」的真因就在唯一键上，
 * 与 {@code cancelled} 标志无关。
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

    /** 消费端幂等闸门：同一个 idempotencyKey 只有第一次能把 cancelled 从 0 改成 1 */
    @Test
    void markCancelledIsIdempotentPerMessageKey() {
        SeckillPurchase purchase = newPurchase(9_801L, 9_802L, "IT-IDEM-1");
        assertThat(purchase.getId()).as("insertPurchase 的 useGeneratedKeys 要回填主键").isNotNull();
        assertThat(seckillDao.markCancelled("IT-IDEM-1")).isEqualTo(1);
        assertThat(seckillDao.markCancelled("IT-IDEM-1")).as("重复投递必须 0 行，否则库存被回补两次").isZero();
        assertThat(seckillDao.markCancelled("IT-IDEM-NOT-EXIST")).isZero();
    }

    /** 已占用件数必须排除已取消的 —— 否则与消费端的库存回补重复扣减（G 用例的 DB 前提） */
    @Test
    void countOccupiedExcludesCancelledPurchases() {
        SeckillPurchase kept = newPurchase(9_811L, 9_812L, "IT-OCC-1");
        SeckillPurchase cancelled = newPurchase(9_813L, 9_812L, "IT-OCC-2");
        assertThat(seckillDao.countOccupied(lastSessionId, 9_812L)).isEqualTo(2);
        assertThat(seckillDao.markCancelled(cancelled.getIdempotencyKey())).isEqualTo(1);
        assertThat(seckillDao.countOccupied(lastSessionId, 9_812L))
                .as("取消掉的那 1 件不再算占用").isEqualTo(1);
        assertThat(seckillDao.countOccupied(lastSessionId, 9_999_999L)).as("没买过的商品占用为 0").isZero();
    }

    /**
     * 两张唯一键就是限购与去重的 DB 兜底：(member,session,product) 一行、idempotency_key 一行。
     * 🔴 顺带钉住 H 用例的真因：**把上一单标记成已取消并不会放开限购键**，
     * 「取消后再抢」在库里仍然被 {@code uk_member_session_product} 拒 —— 口径是否要在业务侧放开属 `T-19`（用户手上），本类只记现状。
     */
    @Test
    void uniqueKeysBackstopDuplicatePurchaseAndIdempotency() {
        SeckillPurchase first = newPurchase(9_821L, 9_822L, "IT-UQ-1");
        assertThatThrownBy(() -> newPurchaseOf(9_821L, 9_822L, "IT-UQ-2"))
                .as("同一会员同场次同商品再插一条要被限购键挡住")
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> newPurchaseOf(9_823L, 9_824L, first.getIdempotencyKey()))
                .as("换人换商品也不行：幂等键本身是唯一的")
                .isInstanceOf(DuplicateKeyException.class);

        assertThat(seckillDao.markCancelled("IT-UQ-1")).isEqualTo(1);
        assertThatThrownBy(() -> newPurchaseOf(9_821L, 9_822L, "IT-UQ-3"))
                .as("上一单已标记取消，重抢仍被同一个键拒（H 用例的库侧真因）")
                .isInstanceOf(DuplicateKeyException.class);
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
