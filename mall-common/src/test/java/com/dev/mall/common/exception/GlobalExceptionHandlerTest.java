package com.dev.mall.common.exception;

import com.dev.mall.common.api.CommonResult;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.dao.NonTransientDataAccessResourceException;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 外部依赖失败类异常的兜底处理单测。
 * 验证两点：① 这一族异常确实转成了统一的可读错误码（前端 C 端先判 statusCode 再判 code，
 * 返回真 500 时它拿不到 message）；② 响应里不带连接串一类的内部信息。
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
    void redisCommandTimeoutIsCoveredByTheAddedFamily() {
        // Redis 故障场景的回归测试：停掉 redis 容器后 Docker 仍占着已发布的端口，
        // 因此 Lettuce 客户端走命令超时而不是连接被拒。改前 QueryTimeoutException 不在处理清单里，
        // 客户端只会拿到裸 HTTP 500 加 Spring Boot 的默认错误体
        CommonResult r = advice.handleDependencyFailure(
                new QueryTimeoutException("Redis command timed out"));

        assertEquals(500, r.getCode());
        assertEquals("服务暂时不可用，请稍后重试", r.getMessage());
        assertFalse(r.getMessage().toLowerCase().contains("redis"), r.getMessage());
    }

    @Test
    void adviceRegistersTheTimeoutFamilyButNotBadSql() throws Exception {
        // 用反射确认已登记的处理类型清单：漏一类就会在生产里又变回裸 500，而普通单测看不出来
        var ann = GlobalExceptionHandler.class
                .getMethod("handleDependencyFailure", Exception.class)
                .getAnnotation(ExceptionHandler.class);
        List<Class<?>> handled = Arrays.asList(ann.value());

        assertTrue(handled.contains(DataAccessResourceFailureException.class), handled.toString());
        assertTrue(handled.contains(RedisConnectionFailureException.class), handled.toString());
        assertTrue(handled.contains(ResourceAccessException.class), handled.toString());
        assertTrue(handled.contains(TransientDataAccessResourceException.class), handled.toString());
        // 反向断言：坏 SQL / 数据完整性问题不能被洗成「服务暂时不可用」——那会把真 bug 藏起来
        assertFalse(handled.contains(NonTransientDataAccessResourceException.class), handled.toString());
        assertFalse(handled.contains(DataIntegrityViolationException.class), handled.toString());
        assertFalse(handled.contains(Exception.class), handled.toString());
    }

    @Test
    void businessFailureMessageStillPassesThroughUnchanged() {
        // 反向断言：本次只加了一族 handler，ApiException（Asserts.fail 走的路）的既有形态不能被改坏
        CommonResult r = advice.handle(new ApiException("订单不属于当前会员"));

        assertEquals(500, r.getCode());
        assertTrue(r.getMessage().contains("订单不属于当前会员"), r.getMessage());
    }
}
