package com.dev.mall.portal.it;

import com.dev.mall.portal.service.OmsPortalOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Q5 步骤 4：支付回调的**服务级**幂等进回归网。钉两件事 ——
 * <ol>
 *   <li>{@code OmsPortalOrderServiceImpl.paySuccess(orderId, payType)}（{@code :272-287}，带 {@code @Transactional}，
 *       第一行就是 {@code paymentIdempotentGuard.markPaidById}）连打两次 ⇒ 第二次 CAS 拿 0 行直接 {@code return 0}，
 *       {@code portalOrderDao.updateSkuStock} 不再执行 ⇒ {@code pms_sku_stock.stock} 只减一次、
 *       {@code lock_stock} 只释放一次。</li>
 *   <li>{@code cancelTimeOutOrder()}（{@code :289-321}）逐单条件取消，**不得把已支付的单扫掉**
 *       （批量无条件置 4 会覆盖并发支付的结果）。</li>
 * </ol>
 *
 * 🔴 这一层不需要会员态：{@code paySuccess}/{@code cancelTimeOutOrder} 都不碰 {@code getCurrentMember()}
 * ⇒ 直接注入 Service 调（sa-token 的上下文只由 web 过滤器建立，Q5-e 那条 {@code RequestContextHolder} 的路已被实测证伪，
 * 见 {@code error/2026-09-22-Q5e轮-sa-token上下文不是RequestContextHolder.md}）。
 *
 * 🔴 号段 99.5 万（99 万段里 {@code SeckillConcurrencyIT} 用的 990_xxx 之外），夹具一律 {@code @AfterEach} 删净 ——
 * {@code SeckillGuardIT} 的收尾守卫是号段级全局断言（{@code oms_order}/{@code pms_sku_stock} 里 {@code id >= 980000}
 * 必须为 0），我的残留会把它的绿变成红。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
class PaymentCallbackIT {

    /** 每次跑都不同的随机串：只为让 sa-token 的 jwt 模式起得来，不落任何像凭据的字面量 */
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long PRODUCT_ID = 995_001L;
    private static final long SKU_CALLBACK = 995_002L;
    private static final long SKU_UNPAID = 995_003L;
    private static final long SKU_PAID = 995_004L;
    private static final long ORDER_CALLBACK = 995_101L;
    private static final long ORDER_RACE = 995_102L;
    private static final long ORDER_TIMEOUT_UNPAID = 995_103L;
    private static final long ORDER_TIMEOUT_PAID = 995_104L;
    // 批11（网外⑤ 丙档）的三条夹具单：一单测「会员取消遇账实不符要回滚」，两单测「同批里坏单不拖累好单」
    private static final long SKU_MEMBER_SHORT = 995_005L;
    private static final long ORDER_MEMBER_SHORT = 995_105L;
    private static final long SKU_BATCH_BAD = 995_006L;
    private static final long ORDER_BATCH_BAD = 995_106L;
    private static final long SKU_BATCH_GOOD = 995_007L;
    private static final long ORDER_BATCH_GOOD = 995_107L;
    // 本批（兜底定时器启用）的夹具单：一条被标成秒杀单的超时待付款，用来钉「全站扫描不碰它」
    private static final long SKU_SECKILL_TYPE = 995_008L;
    private static final long ORDER_SECKILL_TYPE = 995_108L;
    // M9 步骤 0（支付域事件化的前置实测）：钉「回调入口 paySuccessByOrderSn 到底有没有事务」用的两条夹具
    private static final long SKU_S0_SHORT = 995_009L;
    private static final long ORDER_S0_SHORT = 995_109L;
    private static final long SKU_S0_OK = 995_010L;
    private static final long ORDER_S0_OK = 995_110L;
    private static final long MEMBER_ID = 995_301L;

    /** 一单买 2 件：扣减与释放的「一次」和「两次」在数值上必须分得开 */
    private static final int QTY = 2;
    private static final int STOCK_BEFORE = 50;

    @Autowired
    private OmsPortalOrderService portalOrderService;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_CALLBACK + "," + ORDER_RACE + ","
                        + ORDER_TIMEOUT_UNPAID + "," + ORDER_TIMEOUT_PAID + "," + ORDER_MEMBER_SHORT + ","
                        + ORDER_BATCH_BAD + "," + ORDER_BATCH_GOOD + "," + ORDER_SECKILL_TYPE + ","
                        + ORDER_S0_SHORT + "," + ORDER_S0_OK + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_CALLBACK + "," + ORDER_RACE + ","
                        + ORDER_TIMEOUT_UNPAID + "," + ORDER_TIMEOUT_PAID + "," + ORDER_MEMBER_SHORT + ","
                        + ORDER_BATCH_BAD + "," + ORDER_BATCH_GOOD + "," + ORDER_SECKILL_TYPE + ","
                        + ORDER_S0_SHORT + "," + ORDER_S0_OK + ")",
                "DELETE FROM pms_sku_stock WHERE id IN (" + SKU_CALLBACK + "," + SKU_UNPAID + "," + SKU_PAID + ","
                        + SKU_MEMBER_SHORT + "," + SKU_BATCH_BAD + "," + SKU_BATCH_GOOD + "," + SKU_SECKILL_TYPE + ","
                        + SKU_S0_SHORT + "," + SKU_S0_OK + ")",
                "DELETE FROM pms_product WHERE id = " + PRODUCT_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID);
        // 🔴 本类的号段自检：SeckillGuardIT 的收尾守卫是**号段级全局**断言（oms_order / pms_sku_stock 里
        // id >= 980000 必须为 0），我只删自己点名的 id 不够——留一条它就红 8 条。所以离开前自己数一遍。
        assertThat(selectString("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留订单残留").isNull();
        assertThat(selectString("SELECT GROUP_CONCAT(id) FROM pms_sku_stock WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留 SKU 残留").isNull();
    }

    /** 走与夹具同一条裸 JDBC，不经被测映射 */
    private static String selectString(String sql) {
        try (java.sql.Connection c = MallMysqlContainer.connect();
             java.sql.Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    @BeforeEach
    void fixture() {
        removeFixtures();
        MallMysqlContainer.update(
                "INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                        + " VALUES (" + PRODUCT_ID + ", 'IT-payment-probe', 'IT-SN-995001', 99.00, 50, 0, 1, 'it fixture')");
    }

    /**
     * 一条「已下单未支付」的夹具单：SKU 上挂着 {@code lock_stock=QTY}（下单时锁住的量），
     * 订单 {@code status=0}。{@code coupon_id}/{@code use_integration} 一律留 NULL，
     * 这样取消路径不会去碰券表和会员表（{@code bindCouponToOrder}/{@code returnCouponByOrder} 的首行就是 {@code couponId == null} 直接返回（批337：退券那支已并到按 order_id 的那句）。
     */
    private void insertUnpaidOrder(long orderId, long skuId, int stock, int lockStock, int qty) {
        MallMysqlContainer.update(
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (" + skuId + ", " + PRODUCT_ID + ", 'IT-SKU-" + skuId + "', 99.00,"
                        + " " + stock + ", " + lockStock + ")",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                        + " receiver_name, receiver_phone)"
                        + " VALUES (" + orderId + ", " + MEMBER_ID + ", 'IT-PS-" + orderId + "', NOW(), 0, 0, 0,"
                        + " 1, 198.00, 198.00, 0, 0, 'IT name', '19900099500')",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price,"
                        + " product_quantity, product_sku_id, product_sku_code)"
                        + " VALUES (" + (orderId * 10) + ", " + orderId + ", 'IT-PS-" + orderId + "', " + PRODUCT_ID + ","
                        + " 'IT-payment-probe', 99.00, " + qty + ", " + skuId + ", 'IT-SKU-" + skuId + "')");
    }

    private static long stock(long skuId) {
        return MallMysqlContainer.scalarLong("SELECT stock FROM pms_sku_stock WHERE id = " + skuId);
    }

    private static long lockStock(long skuId) {
        return MallMysqlContainer.scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id = " + skuId);
    }

    private static long orderStatus(long orderId) {
        return MallMysqlContainer.scalarLong("SELECT status FROM oms_order WHERE id = " + orderId);
    }

    private static long payType(long orderId) {
        return MallMysqlContainer.scalarLong("SELECT pay_type FROM oms_order WHERE id = " + orderId);
    }

    private static long orderType(long orderId) {
        return MallMysqlContainer.scalarLong("SELECT order_type FROM oms_order WHERE id = " + orderId);
    }

    @Test
    @DisplayName("判据一（顺序两次回调）：第一次置已付并扣 2 件、第二次 CAS 0 行直接 return 0，stock 与 lock_stock 不再变")
    void duplicateCallbackDeductsStockOnlyOnce() {
        insertUnpaidOrder(ORDER_CALLBACK, SKU_CALLBACK, STOCK_BEFORE, QTY, QTY);
        assertThat(stock(SKU_CALLBACK)).as("前置：夹具没插对的话后面全是假绿").isEqualTo(STOCK_BEFORE);
        assertThat(lockStock(SKU_CALLBACK)).isEqualTo(QTY);

        Integer first = portalOrderService.paySuccess(ORDER_CALLBACK, 1);

        assertThat(first).as("第一次回调：一条 SKU 被扣减").isEqualTo(1);
        assertThat(stock(SKU_CALLBACK)).as("扣真实库存").isEqualTo(STOCK_BEFORE - QTY);
        assertThat(lockStock(SKU_CALLBACK)).as("同步释放锁定量").isZero();
        assertThat(orderStatus(ORDER_CALLBACK)).isEqualTo(1);
        assertThat(payType(ORDER_CALLBACK)).isEqualTo(1);

        // 🔴 支付宝回调与主动查单会打同一个订单两次，且两次的 payType 可能不同
        Integer second = portalOrderService.paySuccess(ORDER_CALLBACK, 2);

        assertThat(second).as("第二次必须走 `markPaidById` 的 0 行分支").isZero();
        assertThat(stock(SKU_CALLBACK)).as("🔴 只减一次：再减就是凭空吃掉 2 件真库存").isEqualTo(STOCK_BEFORE - QTY);
        assertThat(lockStock(SKU_CALLBACK)).as("🔴 只释放一次：再释放 lock_stock 会变负").isZero();
        assertThat(payType(ORDER_CALLBACK)).as("被幂等挡下的第二次连支付方式都不该改写").isEqualTo(1);
    }

    /**
     * 判据一的并发形：两个线程同时回调同一单（回调与查单同时到达）。
     * 输的那方 {@code UPDATE ... WHERE status = 0} 会**等行锁**，拿到锁时对方已提交 ⇒ 匹配 0 行 ⇒ {@code return 0}。
     * 内部连跑 3 轮，整条命令再连跑 3 次（并发/幂等类的交账口径）。
     */
    @Test
    @DisplayName("判据一（并发两路回调）：两线程同打一单 -> 恰好一方真扣减，最终 stock=48、lock_stock=0，只写一次")
    void concurrentCallbacksDeductOnlyOnce() throws Exception {
        for (int round = 0; round < 3; round++) {
            removeFixtures();
            fixture();
            insertUnpaidOrder(ORDER_RACE, SKU_CALLBACK, STOCK_BEFORE, QTY, QTY);

            ConcurrentHashMap<String, Integer> outcome = new ConcurrentHashMap<>();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch go = new CountDownLatch(1);
            for (int i = 0; i < 2; i++) {
                final String tag = "c" + i;
                final Integer payType = i + 1;
                pool.submit(() -> {
                    try {
                        go.await(30, TimeUnit.SECONDS);
                        outcome.put(tag, portalOrderService.paySuccess(ORDER_RACE, payType));
                    } catch (Exception e) {
                        throw new IllegalStateException(tag + " 这路回调抛了异常: " + e.getMessage(), e);
                    }
                });
            }
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(120, TimeUnit.SECONDS)).isTrue();

            long winners = outcome.values().stream().filter(v -> v != null && v > 0).count();
            assertThat(winners).as("第 %d 轮两路回调的返回值 %s", round, outcome).isEqualTo(1L);
            assertThat(stock(SKU_CALLBACK)).as("第 %d 轮：只扣一次", round).isEqualTo(STOCK_BEFORE - QTY);
            assertThat(lockStock(SKU_CALLBACK)).as("第 %d 轮：只释放一次，不许写成负数", round).isZero();
            assertThat(orderStatus(ORDER_RACE)).as("第 %d 轮", round).isEqualTo(1);
        }
    }

    /**
     * 判据二：{@code cancelTimeOutOrder()} 逐单 {@code updateOrderStatus(ids, 4, 0)} 条件取消。
     * 🔴 阳性对照是**同批的未付单必须真被扫掉** —— 只断「已付单没被动」的话，
     * 「扫描根本没跑到」「超时窗口算错」这类失灵也会绿，等于没测。
     *
     * <p>返回值按「调用前库里到底有多少条超时未付单」来核，而不是硬编码 1：
     * 容器库里 {@code status=0} 的种子订单也在同一张表里被同一次扫描覆盖，
     * 写死 1 会让这条断言变成对种子数据的猜测。
     */
    @Test
    @DisplayName("判据二：超时扫描把未付单置 4 并释放锁定，🔴 但已支付单的状态与 lock_stock 一处都不动")
    void timeoutCancelNeverSweepsPaidOrders() {
        int overtime = (int) MallMysqlContainer.scalarLong(
                "SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
        // 两条老单：一条待付（该被扫掉）、一条已付（不许被扫）。create_time 落在超时窗口之外
        insertUnpaidOrder(ORDER_TIMEOUT_UNPAID, SKU_UNPAID, STOCK_BEFORE, QTY, QTY);
        insertUnpaidOrder(ORDER_TIMEOUT_PAID, SKU_PAID, 40, 3, QTY);
        MallMysqlContainer.update(
                "UPDATE oms_order SET create_time = DATE_SUB(NOW(), INTERVAL " + (overtime + 30) + " MINUTE)"
                        + " WHERE id IN (" + ORDER_TIMEOUT_UNPAID + "," + ORDER_TIMEOUT_PAID + ")",
                "UPDATE oms_order SET status = 1, pay_type = 1, payment_time = DATE_SUB(NOW(), INTERVAL 60 MINUTE)"
                        + " WHERE id = " + ORDER_TIMEOUT_PAID);

        assertThat(orderStatus(ORDER_TIMEOUT_PAID)).as("前置：已付单是真的已付").isEqualTo(1);
        assertThat(orderStatus(ORDER_TIMEOUT_UNPAID)).as("前置：未付单在超时窗口内").isZero();
        long timedOutUnpaidBefore = MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM oms_order"
                + " WHERE status = 0 AND create_time < DATE_SUB(NOW(), INTERVAL " + overtime + " MINUTE)");
        assertThat(timedOutUnpaidBefore).as("至少含本条夹具的未付单").isGreaterThanOrEqualTo(1L);

        Integer cancelled = portalOrderService.cancelTimeOutOrder();

        assertThat(cancelled).as("逐单取消的条数 == 调用前落在超时窗口里的待付单数")
                .isEqualTo((int) timedOutUnpaidBefore);
        assertThat(orderStatus(ORDER_TIMEOUT_UNPAID)).as("阳性对照：这批扫描确实跑到了我的未付单").isEqualTo(4);
        assertThat(lockStock(SKU_UNPAID)).as("未付单被取消 => 锁定量归还").isZero();
        assertThat(stock(SKU_UNPAID)).as("取消不动真实库存").isEqualTo(STOCK_BEFORE);

        assertThat(orderStatus(ORDER_TIMEOUT_PAID)).as("🔴 已支付单不得被超时扫描关掉").isEqualTo(1);
        assertThat(lockStock(SKU_PAID)).as("🔴 已支付单的锁定量不能被再释放一遍").isEqualTo(3);
        assertThat(stock(SKU_PAID)).isEqualTo(40);
        assertThat(payType(ORDER_TIMEOUT_PAID)).as("支付方式保持原样，没被覆盖成取消态").isEqualTo(1);
    }

    /**
     * 批11 网外⑤ 丙档 · 服务级判据①：会员主动取消时若「要释放的量根本不在这行上」（夹具造的是订单写着 2 件、
     * SKU 上 {@code lock_stock=0} 的形状），守卫给 0 行 ⇒ 抛 ⇒ <b>整单回滚</b>。
     *
     * <p>🔴 回滚的价值全在「状态 CAS 也一起退回」：只回滚库存不回滚状态，就会留下一条
     * {@code status=4 但锁定量没归还} 的单 —— 那正是老写法写负数的起点。
     * 阳性对照用同一套代码走「量够」那一档，缺了它「抛异常」可能只是夹具坏了。
     */
    @Test
    @DisplayName("批11丙① 会员取消遇账实不符：抛 + 整单回滚（状态退回待付、不写负），阳性对照量够就照常取消")
    void memberCancelRollsBackWholeOrderWhenReleaseGuardRejects() {
        insertUnpaidOrder(ORDER_MEMBER_SHORT, SKU_MEMBER_SHORT, STOCK_BEFORE, 0, QTY);
        assertThat(orderStatus(ORDER_MEMBER_SHORT)).as("前置：待付款").isZero();
        assertThat(lockStock(SKU_MEMBER_SHORT)).as("前置：这行一件都没锁").isZero();

        assertThatThrownBy(() -> portalOrderService.cancelOrder(ORDER_MEMBER_SHORT, MEMBER_ID))
                .as("守卫挡住 0 行 ⇒ 必须抛（可重试的入口选择回滚而不是静默跳过）")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("释放库存锁定被守卫挡住");

        assertThat(orderStatus(ORDER_MEMBER_SHORT)).as("🔴 状态 CAS 随事务退回 0，不许留下「已取消但库存没归还」").isZero();
        assertThat(lockStock(SKU_MEMBER_SHORT)).as("🔴 不能被写成 -" + QTY).isZero();
        assertThat(stock(SKU_MEMBER_SHORT)).as("取消路径不许碰真实库存").isEqualTo(STOCK_BEFORE);

        insertUnpaidOrder(ORDER_TIMEOUT_UNPAID, SKU_UNPAID, STOCK_BEFORE, QTY, QTY);
        portalOrderService.cancelOrder(ORDER_TIMEOUT_UNPAID, MEMBER_ID);
        assertThat(orderStatus(ORDER_TIMEOUT_UNPAID)).as("阳性对照：量够 ⇒ 同一套代码正常取消并置 4").isEqualTo(4);
        assertThat(lockStock(SKU_UNPAID)).as("阳性对照：锁定量按件归还").isZero();
    }

    /**
     * 🔴 <b>M9（支付域事件化）步骤 0 = 前置实测，不是功能判据</b>。要量的是一件事：
     * 支付宝回调那条入口 —— {@code AlipayServiceImpl:101/:152 → portalOrderService.paySuccessByOrderSn(...)}
     * —— <b>到底处不处在一个事务里</b>。
     *
     * <p>源码两侧互相矛盾，所以只能实测：实现 {@code :785-797} 的 {@code paySuccessByOrderSn} <b>没有</b>
     * {@code @Transactional}，而它在 {@code :795} 对 {@code paySuccess} 是<b>自调用</b>（绕开代理，那枚注解不生效）；
     * 接口 {@code OmsPortalOrderService.java:54/:134} 两处<b>都挂着</b> {@code @Transactional}
     * ⇒ 生效与否取决于「代理是否回退到接口方法上的事务属性」，⛔ 这种事不许推理定案。
     *
     * <p>为什么这一格决定 M9 的方案：Outbox 的全部价值 = 事件行与状态 CAS 同事务原子。
     * 若这里量到「无事务」⇒ 事务性 Outbox 谈不到（连既有 javadoc
     * {@code deductSkuStockForPayment:535-537}「连幂等闸门那次 status 0→1 一起退回」那句都是空话），
     * 本仓就留着「订单显示已付、库存一件没扣」的分裂态 —— 必须<b>停手报用户</b>，⛔ 不在本批动交易事务语义。
     *
     * <p>取法 = 行为判别而不是读 {@code TransactionSynchronizationManager}（后者只证明"有同步对象"，
     * 前者直接量出"回滚到底有没有发生"）：把 SKU 的 {@code lock_stock} 造成 0（一件都没锁）而订单要 2 件
     * ⇒ {@code updateSkuStock} 拿 0 行 ⇒ 抛；此时<b>状态必须仍是 0</b>。阳性对照走同一条入口、量够那一档，
     * 缺了它「三个读数都没变」可能只是这条路径压根没走到。
     */
    @Test
    @DisplayName("M9 步骤0：回调入口 paySuccessByOrderSn 遇库存守卫挡住 ⇒ 状态 CAS 一起回滚（量这一条入口有没有事务）")
    void callbackEntryByOrderSnRollsBackStatusWhenStockGuardRejects() {
        insertUnpaidOrder(ORDER_S0_SHORT, SKU_S0_SHORT, STOCK_BEFORE, 0, QTY);
        assertThat(orderStatus(ORDER_S0_SHORT)).as("前置：待付款").isZero();
        assertThat(lockStock(SKU_S0_SHORT)).as("前置：这行一件都没锁（守卫注定挡住）").isZero();

        assertThatThrownBy(() -> portalOrderService.paySuccessByOrderSn("IT-PS-" + ORDER_S0_SHORT, 1))
                .as("守卫挡住 0 行 ⇒ 必须抛（抛点是 deductSkuStockForPayment:545）")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("支付扣减被库存守卫挡住");

        assertThat(orderStatus(ORDER_S0_SHORT))
                .as("🔴 本批要量的就是这一格：若无事务，markPaidById 那次 CAS 已自动提交 ⇒ 这里读到 1"
                        + "（＝「已支付但库存没扣」的分裂态，且重复回调被幂等闸门挡回 0，库存再也补不上）").isZero();
        assertThat(payType(ORDER_S0_SHORT))
                .as("支付方式也不该留下（同一句 UPDATE 写的）").isZero();
        assertThat(lockStock(SKU_S0_SHORT)).as("不许被写成 -" + QTY).isZero();
        assertThat(stock(SKU_S0_SHORT)).as("真实库存一件都不该少").isEqualTo(STOCK_BEFORE);

        // 阳性对照：同一条入口、量够 ⇒ 真的置已付并扣减（证明上面那四个"没变"来自回滚，不来自没走到）
        insertUnpaidOrder(ORDER_S0_OK, SKU_S0_OK, STOCK_BEFORE, QTY, QTY);
        portalOrderService.paySuccessByOrderSn("IT-PS-" + ORDER_S0_OK, 1);
        assertThat(orderStatus(ORDER_S0_OK)).as("阳性对照：这条入口本身通得到 paySuccess").isEqualTo(1);
        assertThat(stock(SKU_S0_OK)).as("阳性对照：真扣 QTY 件").isEqualTo(STOCK_BEFORE - QTY);
        assertThat(lockStock(SKU_S0_OK)).as("阳性对照：锁定量同步释放").isZero();
    }

    /**
     * 批11 网外⑤ 丙档 · 服务级判据④：这条是<b>丙 与「推翻条件」的分界</b> ——
     * 超时扫描现在<b>每单一个独立事务</b>（{@code REQUIRES_NEW}），所以同批里一条账实不符的坏单
     * 只回滚它自己，其余好单照常取消。跑不绿就说明丙 选错了，该回到「跳过 + 落一张待人工处理的表」。
     */
    @Test
    @DisplayName("批11丙④ 逐单事务：同批两单，坏的单仍待付款、好的单照常取消（坏单不拖累同批）")
    void oneBadOrderDoesNotBlockTheTimeoutBatch() {
        int overtime = (int) MallMysqlContainer.scalarLong(
                "SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
        insertUnpaidOrder(ORDER_BATCH_BAD, SKU_BATCH_BAD, STOCK_BEFORE, 0, QTY);
        insertUnpaidOrder(ORDER_BATCH_GOOD, SKU_BATCH_GOOD, 40, QTY, QTY);
        MallMysqlContainer.update("UPDATE oms_order SET create_time = DATE_SUB(NOW(), INTERVAL "
                + (overtime + 30) + " MINUTE) WHERE id IN (" + ORDER_BATCH_BAD + "," + ORDER_BATCH_GOOD + ")");

        portalOrderService.cancelTimeOutOrder();

        assertThat(orderStatus(ORDER_BATCH_BAD)).as("🔴 坏单不能被置 4 —— 它一件库存都没归还").isZero();
        assertThat(lockStock(SKU_BATCH_BAD)).as("坏单的 SKU 不能被写成负数").isZero();
        assertThat(orderStatus(ORDER_BATCH_GOOD)).as("同批好单不受拖累").isEqualTo(4);
        assertThat(lockStock(SKU_BATCH_GOOD)).as("好单的锁定量已归还").isZero();
        assertThat(stock(SKU_BATCH_GOOD)).as("取消不动真实库存").isEqualTo(40);
    }

    /**
     * 本批（兜底定时器 {@code OrderTimeOutCancelTask} 从「注释掉的 @Component」改成「配置开门控」）的分工判据：
     * 这把全站扫描<b>只扫普通订单</b>，秒杀单（{@code order_type = 1}）留给 {@code SeckillPreheatTask.sweepUnpaidExpired} ——
     * 只有那条路会同时回补 Redis 余量并标 {@code oms_seckill_purchase.cancelled}。抢过来会留下
     * 「订单关了、余量与限购额度都不退」的半截账，而 {@code cancelled} 仍是 0 ⇒ 校对还会把它算成已占用，
     * 那批货就永久卖不出去（{@code T-41} 登记的面，本批把它挡在 SQL 里）。
     *
     * <p>🔴 阳性对照是同一次调用<b>照常</b>关掉同批的普通单：只断「秒杀单没动」时，
     * 「扫描压根没跑起来」也会绿，等于没测。
     *
     * <p>⚪ 已知边界（不在本条断言范围内）：秒杀单若缺 {@code oms_seckill_purchase} 行，两把扫描都不会再碰它，
     * 会永久占着 {@code lock_stock} ⇒ 那属于批15 的只读对账要报的形状，不是这里能兜住的。
     */
    @Test
    @DisplayName("本批：超时扫描不碰 order_type=1 的秒杀单（状态与 lock_stock 都不动），同批普通单照常被关闭")
    void timeoutCancelDoesNotSweepSeckillOrders() {
        int overtime = (int) MallMysqlContainer.scalarLong(
                "SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
        insertUnpaidOrder(ORDER_SECKILL_TYPE, SKU_SECKILL_TYPE, STOCK_BEFORE, QTY, QTY);
        insertUnpaidOrder(ORDER_TIMEOUT_UNPAID, SKU_UNPAID, STOCK_BEFORE, QTY, QTY);
        MallMysqlContainer.update(
                "UPDATE oms_order SET order_type = 1, create_time = DATE_SUB(NOW(), INTERVAL "
                        + (overtime + 30) + " MINUTE) WHERE id = " + ORDER_SECKILL_TYPE,
                "UPDATE oms_order SET create_time = DATE_SUB(NOW(), INTERVAL " + (overtime + 30)
                        + " MINUTE) WHERE id = " + ORDER_TIMEOUT_UNPAID);

        assertThat(orderType(ORDER_SECKILL_TYPE)).as("前置：夹具真被标成秒杀单").isEqualTo(1);
        assertThat(orderType(ORDER_TIMEOUT_UNPAID)).as("前置：对照单是普通订单").isZero();
        long eligibleBefore = MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM oms_order"
                + " WHERE status = 0 AND IFNULL(order_type, 0) = 0"
                + " AND create_time < DATE_SUB(NOW(), INTERVAL " + overtime + " MINUTE)");
        assertThat(eligibleBefore).as("前置：至少含本条夹具的普通单").isGreaterThanOrEqualTo(1L);

        Integer cancelled = portalOrderService.cancelTimeOutOrder();

        assertThat(cancelled).as("🔴 关闭条数只数普通单：多 1 就是把它扫进来了").isEqualTo((int) eligibleBefore);
        assertThat(orderStatus(ORDER_SECKILL_TYPE)).as("🔴 秒杀单不能被这把扫描置 4").isZero();
        assertThat(lockStock(SKU_SECKILL_TYPE)).as("🔴 秒杀 SKU 的锁定量要留给秒杀链路归还").isEqualTo(QTY);
        assertThat(stock(SKU_SECKILL_TYPE)).as("秒杀 SKU 的真实库存也不动").isEqualTo(STOCK_BEFORE);

        assertThat(orderStatus(ORDER_TIMEOUT_UNPAID)).as("阳性对照：同一次扫描照常关掉普通单").isEqualTo(4);
        assertThat(lockStock(SKU_UNPAID)).as("阳性对照：普通单的锁定量已归还").isZero();
    }

    @Test
    @DisplayName("批345（E1）：支付入账走原子 SQL —— 真库下积分/成长值按订单增量入账（IFNULL+增量的列名与算术现证）")
    void paySuccessCreditsIntegrationByAtomicSql() {
        MallMysqlContainer.update(
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID,
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, integration, growth)"
                        + " VALUES (" + MEMBER_ID + ", 'it_payment_member', 'x', 'it_payment_member', '19900099501', 1, NOW(), 100, 200)");
        insertUnpaidOrder(ORDER_CALLBACK, SKU_CALLBACK, STOCK_BEFORE, QTY, QTY);
        MallMysqlContainer.update("UPDATE oms_order SET integration = 10, growth = 30 WHERE id = " + ORDER_CALLBACK);

        assertThat(portalOrderService.paySuccess(ORDER_CALLBACK, 1)).isEqualTo(1);

        assertThat(MallMysqlContainer.scalarLong("SELECT integration FROM ums_member WHERE id = " + MEMBER_ID))
                .as("积分：100 + 订单增量 10（UmsMemberDao 的 IFNULL+ 算术现证）").isEqualTo(110L);
        assertThat(MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + MEMBER_ID))
                .as("成长值：200 + 30").isEqualTo(230L);
    }
}
