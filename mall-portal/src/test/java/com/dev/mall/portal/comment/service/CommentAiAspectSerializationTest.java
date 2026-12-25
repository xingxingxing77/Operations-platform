package com.dev.mall.portal.comment.service;

import com.dev.mall.portal.comment.service.CommentAiService;

import com.dev.mall.portal.comment.dao.PortalCommentAiDao;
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
 * 商品维度评价聚合 {@code recomputeAspects} 的并发边界测试。
 *
 * <p>要暴露的确切缺陷：recomputeAspects 分三步——读取该商品全部已分析行、逐条 upsert、删除多余行。
 * 这三步原来没有事务、也没有串行保护：同一商品的两条重算交错时，后写的线程可能拿着前者提交
 * 之前的旧读视图收尾，最后一句 {@code deleteAspectsNotIn} 会把前者刚补上的 aspect 删掉。
 * 聚合结果不是"执行期间暂时偏小"，而是永久偏低，要等该商品再来一次分析才能纠正。
 *
 * <p>两条测试是一对，缺一条都会留漏洞：同商品的并发重算在临界区内必须互斥（不串行就失败）；
 * 不同商品的重算必须仍能并行。只测前者的话，把实现改成一把全局大锁也能通过，
 * 但那会把整台机器的评价分析串成一条队，等于把并发问题换成吞吐问题。
 *
 * <p>不起服务、不连数据库、不发网络请求：只给构造器一个连不上的 AI 地址（本测试不触达分析接口），
 * DAO 用 Mockito 桩记录调用顺序与同时在飞的重算数，断言针对的是临界区的排他性，不是某个具体返回值。
 */
class CommentAiAspectSerializationTest {

    private static final long PRODUCT_A = 27L;
    private static final long PRODUCT_B = 28L;   // 与 PRODUCT_A 落在不同锁条带（服务按 product_id 分 64 把锁，27 与 28 取模不同）

    /** 一次重算在这条桩里留下的动作标记：线程|商品|动作。 */
    private static String logOf(String threadName, Long productId, String op) {
        return threadName + "|" + productId + "|" + op;
    }

    /**
     * 桩 DAO：把每次进入/离开临界区的动作记进同一份日志，并在 select 里停留片刻。
     * 停留是必要的：没有停留就没有可被观察到的交错窗口，两条测试都会变成必然通过。
     */
    private static CommentAiService serviceWith(CopyOnWriteArrayList<String> log,
                                                AtomicInteger inflight,
                                                AtomicInteger maxInflight) {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        // 线程名必须在 answer 里现取：建桩时取到的是主线程，那样日志分不出是哪个线程跑的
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

    /** 两个线程先在栅栏会合（这是"两条链真的在争抢"的前置自证，不是事后猜测它们撞上了），再各跑一次重算。 */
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

        // 核心断言：同商品两次重算从未同时处于临界区内
        assertThat(maxInflight.get())
                .as("同商品临界区的最大在飞数（不串行就是 2）；日志=%s", log).isEqualTo(1);
        // 结构自证：每个线程都跑完了 select→upsert→delete 一整段，且两段首尾不相叠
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
