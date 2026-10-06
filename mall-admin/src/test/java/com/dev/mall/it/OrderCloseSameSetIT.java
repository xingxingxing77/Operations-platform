package com.dev.mall.it;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderOperateHistoryMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;
import com.dev.mall.model.OmsOrderOperateHistoryExample;
import com.dev.mall.service.OmsOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批190 · 批181「订单 close 的同集逻辑」的**真库**判据（C 档 · 独立容器 MySQL）。
 *
 * <p>🔴 为什么单测不够：批181 的 A 档判据（{@code OrderCloseHistoryTest}）把 mapper 打了桩，
 * 断言的是"两边的 id 集合一样"这件事**在对象上**成立；而这条链真正在真库上跑的是两段 SQL ——
 * `selectByExample(delete_status=0 AND id IN ids)` + `updateByExampleSelective` + 一条**批量 INSERT**
 * （{@code OmsOrderOperateHistoryDao.insertList}，五列写成一句 `VALUES (..),(..)`）。
 * 列名写错一个、批量语句少一列，桩测**一个字都不会红**。
 *
 * <p>本类只做真表才量得到的事：**已删订单（delete_status=1）既不被改状态、也不留幽灵历史行**，
 * 而"对得上"的那批两条路**严格同集**。夹具复制一条种子订单、`order_sn` 带 UUID；
 * 订单 id 由库自增（MBG 的 insert 列清单不含 id）⇒ 读回 {@code getId()} 再用。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b190-orderclose-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class OrderCloseSameSetIT {

    private static final String NOTE = "IT批190关闭";

    private final List<Long> mine = new ArrayList<>();

    @Autowired
    private OmsOrderService orderService;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private OmsOrderOperateHistoryMapper historyMapper;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @AfterEach
    void removeFixtures() {
        for (long id : mine) {
            OmsOrderOperateHistoryExample hx = new OmsOrderOperateHistoryExample();
            hx.createCriteria().andOrderIdEqualTo(id);
            historyMapper.deleteByExample(hx);
            orderMapper.deleteByPrimaryKey(id);
            assertThat(orderMapper.selectByPrimaryKey(id)).as("本类不得留下残留订单 id=" + id).isNull();
            assertThat(historyCount(List.of(id))).as("历史行也要删净").isZero();
        }
        mine.clear();
    }

    /** 复制一条种子订单成新夹具行；返回**库里回填的真 id**。deleteStatus: 0=在册 / 1=已删。 */
    private long insertOrder(int deleteStatus) {
        List<OmsOrder> seeds = orderMapper.selectByExample(new OmsOrderExample());
        assertThat(seeds).as("夹具需要至少一条种子订单").isNotEmpty();
        OmsOrder o = new OmsOrder();
        BeanUtils.copyProperties(seeds.get(0), o);
        o.setId(null); // MBG 的 insert 列清单不含 id
        o.setOrderSn("IT190-" + UUID.randomUUID());
        o.setStatus(0);
        o.setDeleteStatus(deleteStatus);
        assertThat(orderMapper.insert(o)).isEqualTo(1);
        Long id = o.getId();
        assertThat(id).as("自增 id 应被回填").isNotNull();
        mine.add(id);
        return id;
    }

    private long historyCount(List<Long> orderIds) {
        OmsOrderOperateHistoryExample ex = new OmsOrderOperateHistoryExample();
        ex.createCriteria().andOrderIdIn(orderIds);
        return historyMapper.countByExample(ex);
    }

    @Test
    @DisplayName("批190 判据①：混着已删订单一起关 ⇒ 只关在册的那条，且⛔ 不给已删订单留幽灵历史行")
    void closesOnlyLiveOrdersAndLeavesNoGhostHistory() {
        long live = insertOrder(0);
        long deleted = insertOrder(1);
        assertThat(historyCount(List.of(live, deleted))).as("夹具起点：两条都没有历史").isZero();

        int closed = orderService.close(List.of(live, deleted), NOTE);

        assertThat(closed).as("只关得动在册的那条").isEqualTo(1);
        assertThat(orderMapper.selectByPrimaryKey(live).getStatus()).isEqualTo(4);
        assertThat(orderMapper.selectByPrimaryKey(deleted).getStatus()).as("已删订单状态不许被改").isZero();
        assertThat(historyCount(List.of(live))).as("在册那条有一行历史").isEqualTo(1);
        assertThat(historyCount(List.of(deleted))).as("🔴 幽灵历史行 = 缺陷").isZero();

        OmsOrderOperateHistoryExample hx = new OmsOrderOperateHistoryExample();
        hx.createCriteria().andOrderIdEqualTo(live);
        OmsOrderOperateHistory h = historyMapper.selectByExample(hx).get(0);
        assertThat(h.getOrderStatus()).isEqualTo(4);
        assertThat(h.getNote()).contains(NOTE);
        assertThat(h.getOperateMan()).as("批量 INSERT 的 operate_man 列").isNotNull();
        assertThat(h.getCreateTime()).as("批量 INSERT 的 create_time 列").isNotNull();
    }

    @Test
    @DisplayName("批190 判据②：全部都是已删 ⇒ 0 行、状态不动、一行历史都不写")
    void allDeletedReturnsZeroAndWritesNothing() {
        long deleted = insertOrder(1);
        assertThat(orderService.close(List.of(deleted), NOTE)).isZero();
        assertThat(orderMapper.selectByPrimaryKey(deleted).getStatus()).isZero();
        assertThat(historyCount(List.of(deleted))).isZero();
    }

    @Test
    @DisplayName("批190 判据③：正常关闭 ⇒ 每个 id 恰好一行历史（批量 INSERT 真跑通）")
    void normalCloseWritesOneHistoryRowPerId() {
        long a = insertOrder(0);
        long b = insertOrder(0);
        assertThat(orderService.close(List.of(a, b), NOTE)).isEqualTo(2);
        assertThat(historyCount(List.of(a))).isEqualTo(1);
        assertThat(historyCount(List.of(b))).isEqualTo(1);
        assertThat(orderMapper.selectByPrimaryKey(a).getStatus()).isEqualTo(4);
        assertThat(orderMapper.selectByPrimaryKey(b).getStatus()).isEqualTo(4);
    }
}
