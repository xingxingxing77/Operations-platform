package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.PortalOrderDao;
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
 * BUG-B4 的 {@code T-24}（普通下单锁定的 TOCTOU 超卖）与 {@code T-25}（updateOrderStatus 的状态条件）
 * 从黑盒读数固化成回归网（队列 Q5）。
 *
 * 断言落在 DAO 而不是 {@code generateOrder}：守卫本身在 SQL 里（{@code PortalOrderDao.xml:71-76}），
 * 而走整条下单链路要把购物车、促销、订单落库与 MQ 全拖进上下文 —— 那是 Q5 步骤 2「MockMvc 链路」的活。
 * 这一层先钉住「守卫挡住/放行」与「下单只加 lock_stock、支付才扣 stock」的口径。
 *
 * ✅ 本类**同时覆盖** {@code releaseSkuStockLock} 与 {@code updateSkuStock} 的守卫（批11，网外⑤「丙」档落地）：
 * 两条语句从「多行 CASE + {@code id IN(...)}」改成<b>按 (skuId, qty) 单行 + 下限守卫</b>，
 * 于是「账面量不够」从「静默把 {@code lock_stock} 写成负数（= 凭空多出可卖量，超卖方向）」变成「0 行、由调用方决定回滚」。
 * 服务级的两档处置（会员/扫描抛回滚、MQ 只记错）在 {@code PaymentCallbackIT}，本类只钉 SQL 形状。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class OrderStockGuardIT {

    @Autowired
    private PortalOrderDao orderDao;

    private long nextFixtureId = 960_000L;
    private final List<Long> createdSkuIds = new ArrayList<>();
    private final List<Long> createdOrderIds = new ArrayList<>();

    @AfterEach
    void removeFixtures() {
        if (!createdSkuIds.isEmpty()) {
            String ids = String.join(",", createdSkuIds.stream().map(String::valueOf).toList());
            MallMysqlContainer.update("DELETE FROM pms_sku_stock WHERE id IN (" + ids + ")");
            assertThat(MallMysqlContainer.scalarLong(
                    "SELECT COUNT(*) FROM pms_sku_stock WHERE id IN (" + ids + ")")).as("夹具 SKU 未删净").isZero();
            createdSkuIds.clear();
        }
        if (!createdOrderIds.isEmpty()) {
            String ids = String.join(",", createdOrderIds.stream().map(String::valueOf).toList());
            MallMysqlContainer.update("DELETE FROM oms_order WHERE id IN (" + ids + ")");
            assertThat(MallMysqlContainer.scalarLong(
                    "SELECT COUNT(*) FROM oms_order WHERE id IN (" + ids + ")")).as("夹具订单未删净").isZero();
            createdOrderIds.clear();
        }
    }

    /**
     * T-24 主体：剩余库存 5，20 个线程各锁 1 件 —— 恰好 5 个拿到行数 1，lock_stock 只能到 5，
     * 且 stock 不动（mall 的口径是下单只加 lock_stock，支付才扣 stock）。连跑 3 轮。
     */
    @Test
    void lockSkuStockNeverLetsConcurrentOrdersOversell() throws Exception {
        for (int round = 1; round <= 3; round++) {
            long skuId = newSku(5, 0);
            List<Integer> affected = lockTogether(skuId, 20, 1);
            long winners = affected.stream().filter(rows -> rows == 1).count();

            assertThat(winners).as("第 %d 轮：20 个并发里恰好 5 个抢到", round).isEqualTo(5);
            assertThat(affected).as("第 %d 轮：20 个线程都要有返回，不能靠异常偷偷少跑", round).hasSize(20);
            assertThat(affected.stream().mapToInt(Integer::intValue).sum())
                    .as("第 %d 轮：行数总和只能等于成功件数 5", round).isEqualTo(5);
            assertThat(stockOf(skuId)).as("第 %d 轮：下单阶段 stock 不该动", round).isEqualTo(5);
            assertThat(lockStockOf(skuId)).as("第 %d 轮：lock_stock 等于成功件数", round).isEqualTo(5);
            assertThat(negativeLockRows()).as("第 %d 轮：全表不该出现负 lock_stock 的夹具行", round).isZero();
        }
    }

    /** 守卫是 {@code stock - lock_stock >= count}：等于 0 余额时必须放行，差 1 件时必须 0 行 */
    @Test
    void lockSkuStockGuardComparesRemainingStockInclusively() {
        long exact = newSku(10, 7);
        assertThat(orderDao.lockSkuStock(exact, 3)).as("剩余正好 3 件，>= 守卫要放行").isEqualTo(1);
        assertThat(lockStockOf(exact)).isEqualTo(10);
        assertThat(orderDao.lockSkuStock(exact, 1)).as("已经锁满，第 4 件必须 0 行").isZero();

        long oneShort = newSku(10, 7);
        assertThat(orderDao.lockSkuStock(oneShort, 4)).as("剩余 3 件想买 4 件必须 0 行").isZero();
        assertThat(lockStockOf(oneShort)).as("0 行时不能留下部分扣减").isEqualTo(7);
    }

    /** 支付时的一条带守卫相对更新：同一行 stock 与 lock_stock 一起按件数变化 */
    @Test
    void updateSkuStockDeductsStockAndReleasesLockOnPayment() {
        long skuId = newSku(10, 3);
        assertThat(orderDao.updateSkuStock(skuId, 2)).as("一条 item 改一行").isEqualTo(1);
        assertThat(stockOf(skuId)).as("支付才扣 stock：10-2").isEqualTo(8);
        assertThat(lockStockOf(skuId)).as("同时回退 lock_stock：3-2").isEqualTo(1);
    }

    /**
     * 丙档释放守卫（网外⑤ 的第 1、2 条判据合并成一条）：守卫挡住时<b>行数 0 且列不变</b>，绝不写负。
     *
     * <p>🔴 同形状配<b>阳性对照</b>（{@code lock_stock=2} 释放 1 件必须放行）—— 少了那半边，
     * 「0 行」完全可能是夹具没插对或映射坏了，而不是守卫在起作用。
     */
    @Test
    void releaseGuardRejectsMoreThanWhatIsLocked() {
        long empty = newSku(10, 0);
        assertThat(orderDao.releaseSkuStockLock(empty, 1)).as("一行没锁却要释放 1 件 ⇒ 0 行").isZero();
        assertThat(lockStockOf(empty)).as("🔴 0 行时不能被写成 -1（老写法就在这里造出负 lock = 超卖）").isZero();

        long oneShort = newSku(10, 1);
        assertThat(orderDao.releaseSkuStockLock(oneShort, 2)).as("只锁了 1 件要释放 2 件 ⇒ 0 行").isZero();
        assertThat(lockStockOf(oneShort)).as("0 行必须一个字都不动").isEqualTo(1);

        long enough = newSku(10, 2);
        assertThat(orderDao.releaseSkuStockLock(enough, 1)).as("阳性对照：锁得住就该放行").isEqualTo(1);
        assertThat(lockStockOf(enough)).as("相对更新 2-1，不是绝对值覆盖").isEqualTo(1);

        assertThat(negativeLockRows()).as("跑完这一批，96 万段不得出现负的 lock_stock").isZero();
    }

    /**
     * 支付扣减守卫（网外⑤ 的第 3 条 SQL 侧）：{@code stock} 与 {@code lock_stock} 两道下限，
     * 任一不过就<b>整行不动</b> —— 老写法是两列各自一条 CASE，会出现「扣了 stock 却没回退 lock」这种半截账。
     */
    @Test
    void updateSkuStockGuardRejectsInsufficientStockOrLock() {
        long stockShort = newSku(1, 3);
        assertThat(orderDao.updateSkuStock(stockShort, 2)).as("stock=1 要扣 2 件 ⇒ 0 行").isZero();
        assertThat(stockOf(stockShort)).as("0 行不能留下部分扣减").isEqualTo(1);
        assertThat(lockStockOf(stockShort)).as("两列同一条语句，任一守卫不过整行不动").isEqualTo(3);

        long lockShort = newSku(50, 1);
        assertThat(orderDao.updateSkuStock(lockShort, 2)).as("lock_stock=1 要扣 2 件 ⇒ 0 行").isZero();
        assertThat(stockOf(lockShort)).as("🔴 不能只扣 stock 而不回退 lock").isEqualTo(50);

        long ok = newSku(5, 2);
        assertThat(orderDao.updateSkuStock(ok, 2)).as("阳性对照：两列都够就放行").isEqualTo(1);
        assertThat(stockOf(ok)).as("5-2").isEqualTo(3);
        assertThat(lockStockOf(ok)).as("2-2").isZero();
        assertThat(negativeLockRows()).as("全段不得出现负值").isZero();
    }

    /**
     * T-25 / 支付幂等闸门的形状：expectStatus 不匹配即 0 行，重复回调第二次拿不到行数。
     * expectStatus 传 null 是无条件改（后台批量操作用的就是这一档），照实钉住现状口径。
     */
    @Test
    void updateOrderStatusOnlyRewritesWhenExpectedStatusMatches() {
        long orderId = newOrder(0);
        assertThat(orderDao.updateOrderStatus(List.of(orderId), 1, 0)).as("首次回调：0→1").isEqualTo(1);
        assertThat(statusOf(orderId)).isEqualTo(1);
        assertThat(orderDao.updateOrderStatus(List.of(orderId), 1, 0)).as("重复回调必须 0 行").isZero();
        assertThat(statusOf(orderId)).as("重复回调不能把已付单改回别的状态").isEqualTo(1);
        assertThat(orderDao.updateOrderStatus(List.of(orderId), 4, 0)).as("已付单不能被超时取消覆盖").isZero();
        assertThat(statusOf(orderId)).isEqualTo(1);

        assertThat(orderDao.updateOrderStatus(List.of(orderId), 2, null)).as("expectStatus=null 是无条件改").isEqualTo(1);
        assertThat(statusOf(orderId)).isEqualTo(2);

        long missing = 999_999L;
        assertThat(orderDao.updateOrderStatus(List.of(missing), 1, 0)).as("不存在的订单 0 行").isZero();
    }

    /** 20 个线程卡在同一个栅栏后一起进 UPDATE，把 InnoDB 行锁的竞争窗口压到最小 */
    private List<Integer> lockTogether(long skuId, int threads, int count) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return orderDao.lockSkuStock(skuId, count);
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

    private long newSku(int stock, int lockStock) {
        long id = nextFixtureId++;
        createdSkuIds.add(id);
        MallMysqlContainer.update("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                + " VALUES (" + id + ", 1, 'IT-SKU-" + id + "', 9.90, " + stock + ", " + lockStock + ")");
        return id;
    }

    private long newOrder(int status) {
        long id = nextFixtureId++;
        createdOrderIds.add(id);
        MallMysqlContainer.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type,"
                + " total_amount, pay_amount, receiver_name, receiver_phone)"
                + " VALUES (" + id + ", 9101, 'IT" + id + "', NOW(), " + status + ", 0, 9.90, 9.90, 'it', '13800000000')");
        return id;
    }

    private long stockOf(long skuId) {
        return MallMysqlContainer.scalarLong("SELECT stock FROM pms_sku_stock WHERE id = " + skuId);
    }

    private long lockStockOf(long skuId) {
        return MallMysqlContainer.scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id = " + skuId);
    }

    /** 夹具行都在 96 万段，负数只会是守卫失守造成的 */
    private long negativeLockRows() {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM pms_sku_stock WHERE id >= 960000 AND (lock_stock < 0 OR stock < 0)");
    }

    private long statusOf(long orderId) {
        return MallMysqlContainer.scalarLong("SELECT status FROM oms_order WHERE id = " + orderId);
    }
}
