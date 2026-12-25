package com.dev.mall.portal.shared.util;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.portal.order.dao.PortalOrderDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 判据：{@link OrderSnSequence} 的计数丢失恢复与撞号重试（R-P4-2）。
 *
 * <p>夹具：{@code StringRedisTemplate} 用 Mockito 应答器模拟内存 KV（只实现组件用到的
 * hasKey / setIfAbsent / increment / execute 四个动作，脚本按文本语义手写模拟）；
 * {@code PortalOrderDao} 是 Mockito mock，用来给出"库里当天最大序号"。
 */
class OrderSnSequenceTest {

    private static final String DATE = "20261215";
    /** 键名按 application.yml 的 `redis.key.orderId: 'oms:orderId'` 拼出（orderId 与日期之间没有冒号）。 */
    private static final String KEY = "mall-dev:oms:orderId" + DATE;

    private Map<String, String> store;
    private PortalOrderDao dao;
    private OrderSnSequence sequence;

    @BeforeEach
    void setUp() {
        store = new HashMap<>();
        dao = Mockito.mock(PortalOrderDao.class);
        StringRedisTemplate template = fakeTemplate();
        sequence = new OrderSnSequence();
        ReflectionTestUtils.setField(sequence, "stringRedisTemplate", template);
        ReflectionTestUtils.setField(sequence, "portalOrderDao", dao);
        ReflectionTestUtils.setField(sequence, "redisDatabase", "mall-dev");
        ReflectionTestUtils.setField(sequence, "redisKeyOrderId", "oms:orderId");
    }

    @Test
    @DisplayName("① 键缺失 + 库里当天最大 5 ⇒ 补计数到 5 后自增得 6；再取一次得 7 且不再查库")
    void missingKeySeedsFromDbMaxThenIncrements() {
        Mockito.when(dao.selectMaxOrderSnSequence(DATE)).thenReturn(5L);

        assertThat(sequence.next(DATE)).isEqualTo(6L);
        assertThat(store.get(KEY)).as("种子写回计数键").isEqualTo("6");
        assertThat(sequence.next(DATE)).isEqualTo(7L);
        Mockito.verify(dao, Mockito.times(1)).selectMaxOrderSnSequence(DATE);
    }

    @Test
    @DisplayName("② 键已存在 ⇒ 直接自增，不查库")
    void existingKeyIncrementsWithoutDb() {
        store.put(KEY, "9");

        assertThat(sequence.next(DATE)).isEqualTo(10L);
        Mockito.verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("③ 键缺失且库里当天没有订单 ⇒ 从 1 开始")
    void emptyDbStartsAtOne() {
        Mockito.when(dao.selectMaxOrderSnSequence(DATE)).thenReturn(0L);

        assertThat(sequence.next(DATE)).isEqualTo(1L);
    }

    @Test
    @DisplayName("④ 撞号后补计数只升不降：2→10 抬上去得 11；20 不被 10 压回去")
    void reseedOnlyRaisesCounter() {
        store.put(KEY, "2");
        Mockito.when(dao.selectMaxOrderSnSequence(DATE)).thenReturn(10L);

        sequence.reseedFromDb(DATE);
        assertThat(store.get(KEY)).isEqualTo("10");
        assertThat(sequence.next(DATE)).isEqualTo(11L);

        store.put(KEY, "20");
        sequence.reseedFromDb(DATE);
        assertThat(store.get(KEY)).as("计数跑在库前面时不得被压回去").isEqualTo("20");
        assertThat(sequence.next(DATE)).isEqualTo(21L);
    }

    @Test
    @DisplayName("⑤ 插入撞唯一键 ⇒ 补计数、重生成单号、重试一次成功")
    void insertRetriesOnceAfterReseed() {
        OmsOrder order = new OmsOrder();
        order.setOrderSn("202612150101000005");
        OmsOrderMapper mapper = Mockito.mock(OmsOrderMapper.class);
        AtomicInteger inserts = new AtomicInteger();
        Mockito.when(mapper.insert(Mockito.any(OmsOrder.class))).thenAnswer(inv -> {
            if (inserts.incrementAndGet() == 1) {
                throw new DuplicateKeyException("Duplicate entry '202612150101000005' for key 'oms_order.uk_order_sn'");
            }
            return 1;
        });
        Mockito.when(dao.selectMaxOrderSnSequence(DATE)).thenReturn(10L);
        Runnable regenerate = () -> order.setOrderSn("202612150101000011");

        sequence.insertReseedingOnDuplicate(order, mapper, regenerate);

        assertThat(inserts.get()).as("首次失败 + 重试一次").isEqualTo(2);
        assertThat(order.getOrderSn()).isEqualTo("202612150101000011");
        assertThat(store.get(KEY)).as("补计数抬到库里最大值 10").isEqualTo("10");
        Mockito.verify(dao).selectMaxOrderSnSequence(DATE);
    }

    @Test
    @DisplayName("⑥ 重试后仍撞 ⇒ 抛明确错误（不静默吞掉，也不无限重试）")
    void insertFailsTwiceWithExplicitError() {
        OmsOrder order = new OmsOrder();
        order.setOrderSn("202612150101000005");
        OmsOrderMapper mapper = Mockito.mock(OmsOrderMapper.class);
        Mockito.when(mapper.insert(Mockito.any(OmsOrder.class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry '202612150101000005' for key 'oms_order.uk_order_sn'"));
        Mockito.when(dao.selectMaxOrderSnSequence(DATE)).thenReturn(10L);

        assertThatThrownBy(() -> sequence.insertReseedingOnDuplicate(order, mapper,
                () -> order.setOrderSn("202612150101000011")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("订单号重复");
        Mockito.verify(mapper, Mockito.times(2)).insert(Mockito.any(OmsOrder.class));
    }

    @Test
    @DisplayName("⑦ 撞的不是 order_sn 唯一键 ⇒ 不补计数不重试，原样抛给调用方（R-P4-4 请求号唯一索引）")
    void otherUniqueKeyDuplicateIsRethrownWithoutReseed() {
        OmsOrder order = new OmsOrder();
        order.setOrderSn("202612150101000005");
        OmsOrderMapper mapper = Mockito.mock(OmsOrderMapper.class);
        Mockito.when(mapper.insert(Mockito.any(OmsOrder.class)))
                .thenThrow(new DuplicateKeyException(
                        "Duplicate entry '1-it-key' for key 'oms_order.uk_member_submit_request_no'"));

        assertThatThrownBy(() -> sequence.insertReseedingOnDuplicate(order, mapper, () -> { }))
                .isInstanceOf(DuplicateKeyException.class);
        Mockito.verify(mapper, Mockito.times(1)).insert(Mockito.any(OmsOrder.class));
        Mockito.verifyNoInteractions(dao);
    }

    @SuppressWarnings("unchecked")
    private StringRedisTemplate fakeTemplate() {
        StringRedisTemplate template = Mockito.mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
        Mockito.when(template.opsForValue()).thenReturn(ops);
        Mockito.when(template.hasKey(Mockito.anyString())).thenAnswer(inv -> store.containsKey((String) inv.getArgument(0)));
        Mockito.when(ops.get(Mockito.anyString())).thenAnswer(inv -> store.get((String) inv.getArgument(0)));
        Mockito.when(ops.setIfAbsent(Mockito.anyString(), Mockito.anyString())).thenAnswer(inv ->
                store.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        Mockito.when(ops.increment(Mockito.anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            long cur = store.containsKey(key) ? Long.parseLong(store.get(key)) : 0L;
            store.put(key, Long.toString(cur + 1));
            return cur + 1;
        });
        Mockito.when(template.execute(Mockito.any(RedisScript.class), Mockito.anyList(), Mockito.any()))
                .thenAnswer(inv -> {
                    Object[] raw = inv.getArguments();
                    Object[] args = raw.length > 2 ? Arrays.copyOfRange(raw, 2, raw.length) : new Object[0];
                    return execute(inv.getArgument(0), inv.getArgument(1), args);
                });
        return template;
    }

    private Long execute(RedisScript<?> script, List<String> keys, Object[] args) {
        if (script == OrderSnSequence.RAISE_TO_AT_LEAST) {
            String key = keys.get(0);
            long cur = store.containsKey(key) ? Long.parseLong(store.get(key)) : 0L;
            long want = Long.parseLong(String.valueOf(args[0]));
            if (cur < want) {
                store.put(key, Long.toString(want));
                return want;
            }
            return cur;
        }
        return null;
    }
}
