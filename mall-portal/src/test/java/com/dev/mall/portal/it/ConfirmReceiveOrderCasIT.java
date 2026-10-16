package com.dev.mall.portal.it;

import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.OmsPortalOrderService;
import com.dev.mall.portal.service.UmsMemberService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * MO-M11 工单 **11-3** 判据（卡 M11）：会员**确认收货**的 **CAS**。
 *
 * <p>改前（判据先行应当红）：{@code confirmReceiveOrder} 先读 {@code status==2} 做前置校验，随后
 * {@code orderMapper.updateByPrimaryKey(order)} —— 🔴 **按 id 的全行无条件覆盖**（把刚从库里读出来的所有列原样写回，
 * 只改了三列）。前置校验与写入之间**没有条件更新**：两发并发（或重复点一下）都能过校验、都能写成功，
 * {@code receive_time} 被后一发覆盖。
 *
 * <p>四格：① 正向（已发货 status=2 ⇒ 确认收获，三列落地）；② 越状态（status=0 未发货）⇒ 抛错且整行不变；
 * ③ 越状态（status=3 已收货）⇒ 抛错且整行不变；④ **并发两发 ⇒ 恰一次成功**（CAS 的承重格：改前两发都会"成功"）。
 *
 * <p>🔴 会员上下文用 {@code @MockBean} 顶掉（本卡只判「状态门 + CAS」，不判登录链路 —— 登录链路由既有
 * {@code MemberAuthIT} 一族承重）。夹具号段 995_8xx，{@code @AfterEach} 删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-m11-cas-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
})
class ConfirmReceiveOrderCasIT {

    private static final long ORDER_ID = 995_830L;
    private static final long MEMBER_ID = 995_804L;
    private static final String ORDER_SN = "IT-M11-995830";
    private static final String TEST_ONLY_JWT_SECRET = "it-m11-cas-" + UUID.randomUUID();

    @Autowired
    private OmsPortalOrderService portalOrderService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockBean
    private UmsMemberService memberService;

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

    private void seedOrder(int status) {
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                + " VALUES (?, ?, ?, NOW() - INTERVAL 3 DAY, ?, 2, 0, 1, 10.00, 10.00, 0, 0, 'IT-11-3', '19900000001')",
                ORDER_ID, MEMBER_ID, ORDER_SN, status);
        UmsMember m = new UmsMember();
        m.setId(MEMBER_ID);
        when(memberService.getCurrentMember()).thenReturn(m);
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT status, confirm_status, receive_time, modify_time"
                + " FROM oms_order WHERE id = ?", ORDER_ID);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
    }

    @Test
    @DisplayName("11-3①：已发货(status=2) ⇒ 确认收货，三列落地")
    void shippedCanBeConfirmed() {
        seedOrder(2);
        portalOrderService.confirmReceiveOrder(ORDER_ID);
        Map<String, Object> r = row();
        assertThat(r.get("status")).isEqualTo(3);
        assertThat(r.get("confirm_status")).isEqualTo(1);
        assertThat(r.get("receive_time")).as("确认收货必须落 receive_time").isNotNull();
    }

    @Test
    @DisplayName("11-3②：未发货(status=0) ⇒ 抛错且整行不变")
    void notShippedRefused() {
        seedOrder(0);
        Map<String, Object> before = row();
        assertThatThrownBy(() -> portalOrderService.confirmReceiveOrder(ORDER_ID))
                .as("未发货不许确认收货").hasMessageContaining("还未发货");
        assertThat(row()).isEqualTo(before);
    }

    @Test
    @DisplayName("11-3③：已收货(status=3) ⇒ 抛错且整行不变（幂等入口被前置校验挡住）")
    void alreadyReceivedRefused() {
        seedOrder(3);
        Map<String, Object> before = row();
        assertThatThrownBy(() -> portalOrderService.confirmReceiveOrder(ORDER_ID))
                .as("重复确认必须被挡").hasMessageContaining("还未发货");
        assertThat(row()).isEqualTo(before);
    }

    @Test
    @DisplayName("11-3⑤：顺序两发 ⇒ 第二发被挡，且 receive_time 逐字保持第一发那一枚（钉非 null 同值）")
    void secondCallKeepsFirstReceiveTime() {
        seedOrder(2);
        portalOrderService.confirmReceiveOrder(ORDER_ID);
        Map<String, Object> afterFirst = row();
        // 阳性对照：第一发真落了时间戳，否则下一格的「同值」是拿 null 比 null，恒真
        assertThat(afterFirst.get("receive_time")).as("第一发必须落 receive_time").isNotNull();
        assertThat(afterFirst.get("status")).isEqualTo(3);
        assertThatThrownBy(() -> portalOrderService.confirmReceiveOrder(ORDER_ID))
                .as("重复确认第二发必须被挡（0 行）").hasMessageContaining("还未发货");
        assertThat(row()).as("第二发不许重写任何一列，含 receive_time").isEqualTo(afterFirst);
    }

    @Test
    @DisplayName("11-3④：并发两发 ⇒ 恰一次成功（CAS 承重格：改前两发都会成功）")
    void concurrentConfirmIsExactlyOnce() throws Exception {
        seedOrder(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    portalOrderService.confirmReceiveOrder(ORDER_ID);
                    ok.incrementAndGet();
                } catch (Exception e) {
                    fail.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertThat(ok.get()).as("条件更新下必须有且只有一发成功").isEqualTo(1);
        assertThat(fail.get()).as("另一发必须被挡住").isEqualTo(1);
        assertThat(row().get("status")).isEqualTo(3);
        assertThat(row().get("confirm_status")).isEqualTo(1);
    }
}
