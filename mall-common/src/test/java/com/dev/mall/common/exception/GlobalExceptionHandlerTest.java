package com.dev.mall.common.exception;

import com.dev.mall.common.api.CommonResult;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 外部依赖失败类异常的兜底单测（D39 的 b 方案）。
 * 钉两件事：① 这一族确实转成了 body 码（前端 C 端先判 statusCode 再判 code，真 500 时它拿不到 message）；
 * ② 响应里不带连接串一类的内部信息。
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler advice = new GlobalExceptionHandler();

    @Test
    void dependencyFailuresBecomeReadableBodyCode() {
        CommonResult r1 = advice.handleDependencyFailure(
                new DataAccessResourceFailureException("could not get jdbc connection from pool"));
        CommonResult r2 = advice.handleDependencyFailure(
                new RedisConnectionFailureException("Unable to connect to Redis", new RuntimeException()));

        assertEquals(500, r1.getCode());
        assertEquals("服务暂时不可用，请稍后重试", r1.getMessage());
        assertEquals("服务暂时不可用，请稍后重试", r2.getMessage());
    }

    @Test
    void dependencyFailureMessageDoesNotLeakConnectionDetails() {
        CommonResult r = advice.handleDependencyFailure(new DataAccessResourceFailureException(
                "Communications link failure jdbc:mysql://10.0.0.7:3306/mall?password=root"));

        assertFalse(r.getMessage().contains("jdbc"), r.getMessage());
        assertFalse(r.getMessage().contains("10.0.0.7"), r.getMessage());
        assertFalse(r.getMessage().contains("password"), r.getMessage());
    }

    @Test
    void businessFailureMessageStillPassesThroughUnchanged() {
        // 反向断言：本次只加了一族 handler，ApiException（Asserts.fail 走的路）的既有形态不能被改坏
        CommonResult r = advice.handle(new ApiException("订单不属于当前会员"));

        assertEquals(500, r.getCode());
        assertTrue(r.getMessage().contains("订单不属于当前会员"), r.getMessage());
    }
}
