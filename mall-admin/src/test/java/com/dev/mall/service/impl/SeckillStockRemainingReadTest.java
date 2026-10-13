package com.dev.mall.service.impl;

import com.dev.mall.dao.SeckillStockAdminDao;
import com.dev.mall.dto.SeckillStockView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 批345 · E 段复核（后端 E8）：秒杀看板读余量遇**非数字脏值**不许整页 500。
 *
 * <p>改前 {@code readRemaining} 直接 {@code Integer.parseInt(value)}：键被外部写坏、
 * 或历史序列化遗留时，后台看板（{@code stock()} 走的就是这条读路）整页抛出。
 * 现在按"读不出"处理（返回 null，与键不存在同口径，交给校准/预热链按 DB 差值重建）。
 *
 * <p>零容器：dao 与 redis 模板都是替身；Lua 脚本在构造期从 classpath 加载（真加载，不是桩）。
 */
class SeckillStockRemainingReadTest {

    private final SeckillStockAdminDao stockDao = mock(SeckillStockAdminDao.class);
    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    private final SeckillStockAdminServiceImpl service = new SeckillStockAdminServiceImpl();

    private static final long GOODS_ID = 5L;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "stockDao", stockDao);
        ReflectionTestUtils.setField(service, "redisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "namespace", "it-b345-ns");
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        SeckillStockView view = new SeckillStockView();
        view.setSessionId(9L);
        view.setProductId(26L);
        view.setTotalStock(100);
        when(stockDao.selectStockView(GOODS_ID)).thenReturn(view);
    }

    @Test
    @DisplayName("E段-批345 阳性对照：正常数字照读（值 = 库存键里的数）")
    void numericValueIsReadBack() {
        when(valueOps.get(anyString())).thenReturn("7");

        assertThat(service.stock(GOODS_ID).getRedisRemaining()).isEqualTo(7);
    }

    @Test
    @DisplayName("E段-批345：非数字脏值 ⇒ 不炸、按「读不出」返回 null（改前这里 parseInt 直抛 ⇒ 看板整页 500）")
    void nonNumericValueDegradesToNull() {
        when(valueOps.get(anyString())).thenReturn("abc");

        assertThatCode(() -> service.stock(GOODS_ID)).doesNotThrowAnyException();
        assertThat(service.stock(GOODS_ID).getRedisRemaining()).isNull();
    }

    @Test
    @DisplayName("E段-批345：键不存在 ⇒ null（既有口径，没被本次改动带翻面）")
    void missingKeyStaysNull() {
        when(valueOps.get(anyString())).thenReturn(null);

        assertThat(service.stock(GOODS_ID).getRedisRemaining()).isNull();
    }
}
