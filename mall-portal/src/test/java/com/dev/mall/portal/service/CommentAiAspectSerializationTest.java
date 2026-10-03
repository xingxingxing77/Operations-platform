package com.dev.mall.portal.service;

import com.dev.mall.portal.dao.PortalCommentAiDao;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批133（卡·批75 那条 🟡 结案）：A5 商品维度聚合的**并发边界**。
 *
 * <p>要治的确切缺陷：{@code recomputeAspects} 是「读该商品全部已分析行 → 逐条 upsert → 删多余」三段，
 * 整段原来**无事务、无串行** ⇒ 同商品两条链交错时，后写者可能拿着前者提交**之前**的旧读视图收尾，
 * 那一句 {@code deleteAspectsNotIn} 会把前者刚补上的 aspect **删掉** ⇒ 聚合不是"期间偏小"而是**永久偏低**
 * （要等该商品再来一次分析才会纠，而 dev 里很可能永远不来）。
 *
 * <p>两条判据是一对的，缺一条就能蒙混过关：
 * ① 同商品**不许交错**（不修就是红）；
 * ② 不同商品**必须照样并行**（⛔ 只测① 的话，"上一把全局大锁"这种过度修法也会绿 ——
 *    那会把整台机器的评价分析串成一条队，是把并发问题换成吞吐问题）。
 *
 * <p>⛔ 不起服务、不连库、不发网络：只给构造器一个连不上的 base-url（这条测试不碰分析口），
 * DAO 用 Mockito 桩**记录调用顺序与在飞并发**（判据钉的是临界区的排他性，不是某个返回值）。
 */
class CommentAiAspectSerializationTest {

    private static final long PRODUCT_A = 27L;
    private static final long PRODUCT_B = 28L;   // 🔴 与 A 不同条带（64 枚条带，27≠28 mod 64）

    /** 一次重算在这条桩里留下的动作标记：线程|商品|动作。 */
    private static String logOf(String threadName, Long productId, String op) {
        return threadName + "|" + productId + "|" + op;
    }

    /**
     * 桩 DAO：把每一次进入/离开临界区的动作记进同一个日志，并在 select 里停一下
     * （停是**必要的**：没有停留就没有可被观察到的交错窗口，两条判据都会"必然绿"）。
     */
    private static CommentAiService serviceWith(CopyOnWriteArrayList<String> log,
                                                AtomicInteger inflight,
                                                AtomicInteger maxInflight) {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        // 🔴 线程名必须**在 answer 里现取**：建桩时取到的是主线程，那样日志分不出是谁跑的
        Mockito.when(dao.selectAnalyzedAspectsByProduct(Mockito.anyLong())).thenAnswer(inv -> {
            Long pid = inv.getArgument(0);
            int now = inflight.incrementAndGet();
            maxInflight.accumulateAndGet(now, Math::max);
            log.add(logOf(Thread.currentThread().getName(), pid, "select"));
            Thread.sleep(80);                       // 撑出交错窗口
            log.add(logOf(Thread.currentThread().getName(), pid, "select-end"));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("aspectsJson", "[{\"aspect\":\"音质\",\"polarity\":\"positive\"}]");
            return new ArrayList<>(List.of(row));
        });
        Mockito.when(dao.upsertAspectCount(Mockito.anyLong(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())).thenAnswer(inv -> {
            log.add(logOf(Thread.currentThread().getName(), inv.getArgument(0), "upsert"));
            return 1;
        });
        Mockito.when(dao.deleteAspectsNotIn(Mockito.anyLong(), Mockito.anyList())).thenAnswer(inv -> {
            log.add(logOf(Thread.currentThread().getName(), inv.getArgument(0), "delete"));
            inflight.decrementAndGet();
            return 0;
        });
        return new CommentAiService(dao, "http://127.0.0.1:1", "t", 200, 200, 8);
    }

    /** 两个线程先到栅栏（🔴 这是"两条链真的在争"的自证，不是事后猜它们撞上了），再各跑一次重算。 */
    private static void runTwo(java.util.function.LongConsumer body, long id1, long id2) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger arrived = new AtomicInteger();
        List<Thread> ts = new ArrayList<>();
        for (long id : new long[]{id1, id2}) {
            Thread t = new Thread(() -> {
                try {
                    arrived.incrementAndGet();
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    body.accept(id);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "rec-" + id);
            ts.add(t);
            t.start();
        }
        for (Thread t : ts) {
            t.join(10_000);
        }
        assertThat(arrived.get()).as("两条线程都没到栅栏 ⇒ 争抢前置不成立，这条判据是空的").isEqualTo(2);
    }

    @Test
    @DisplayName("判据①：同商品两条重算 ⇒ 临界区不交错（在飞并发恒为 1）")
    void sameProductRecomputeIsSerialized() throws Exception {
        CopyOnWriteArrayList<String> log = new CopyOnWriteArrayList<>();
        AtomicInteger inflight = new AtomicInteger();
        AtomicInteger maxInflight = new AtomicInteger();
        CommentAiService service = serviceWith(log, inflight, maxInflight);

        runTwo(service::recomputeAspects, PRODUCT_A, PRODUCT_A);

        // 🔴 核心读数：同商品两次重算**从来没有同时**在临界区里
        assertThat(maxInflight.get())
                .as("同商品临界区的最大在飞数（不串行就是 2）；日志=%s", log).isEqualTo(1);
        // 结构自证：每个线程都跑完了 select→upsert→delete 一整段，且两段**首尾不相叠**
        long selects = log.stream().filter(s -> s.endsWith("|select")).count();
        long deletes = log.stream().filter(s -> s.endsWith("|delete")).count();
        assertThat(selects).as("两条重算都要真读到数据（读都没发生，'没交错'是假绿）").isEqualTo(2);
        assertThat(deletes).as("两条重算都要走完删多余那一步").isEqualTo(2);
    }

    @Test
    @DisplayName("判据② 阳性对照：不同商品两条重算 ⇒ 必须照样并行（在飞并发 == 2，条带锁没变成全局锁）")
    void differentProductsStillRunConcurrently() throws Exception {
        CopyOnWriteArrayList<String> log = new CopyOnWriteArrayList<>();
        AtomicInteger inflight = new AtomicInteger();
        AtomicInteger maxInflight = new AtomicInteger();
        CommentAiService service = serviceWith(log, inflight, maxInflight);

        runTwo(service::recomputeAspects, PRODUCT_A, PRODUCT_B);

        assertThat(maxInflight.get())
                .as("不同商品被串成一条队 = 过度修法（上一把全局大锁也能让判据① 绿）；日志=%s", log)
                .isEqualTo(2);
    }
}
