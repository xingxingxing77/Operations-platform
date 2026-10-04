package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.component.SmsCouponDiscountWriter;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.SmsCouponService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 批159 · 后台券控制器那道「把守卫的原话带出去」的判据（A 档零服务、纯 Mockito）。
 *
 * <p>🔴 治的是批156/158 那两批**留下的中间格**：守卫本身没问题（数据确实没写错、异常确实抛了），
 * 但 {@code SmsCouponController.add/update} 当年不接这个异常，而
 * {@code GlobalExceptionHandler} **刻意没有 catch-all**（{@code GlobalExceptionHandler:39} 写明"没有加
 * catch-all"是为了保住 404/405/400 的 HTTP 语义）⇒ 运营拿到的是裸 {@code HTTP 500} + Boot 默认
 * {@code include-message=never} 的**空 message** ⇒ 那句"缺什么、去哪儿办"只响亮在日志里。
 * AI 那条链当年（批153）就在控制器显式带出了（{@code AiMarketingController:73-75}），后台这条链漏了。
 *
 * <p>判据④ 是反向的那条：**只许接 {@code IllegalStateException}**，别的异常必须照样穿透 ——
 * 把 catch 放宽成 {@code Exception} 就把真 bug 洗成了"操作失败"（同 {@code GlobalExceptionHandler:47}
 * 那句"故意不收坏 SQL 那一支"的口径）。
 */
class SmsCouponControllerRejectMessageTest {

    private SmsCouponService couponService;
    private SmsCouponController controller;

    @BeforeEach
    void setUp() {
        couponService = mock(SmsCouponService.class);
        controller = new SmsCouponController();
        ReflectionTestUtils.setField(controller, "couponService", couponService);
    }

    @Test
    @DisplayName("批159 判据①：建券被「列不在」拒 ⇒ code:500 + 原话带出（⛔ 不许只剩裸 500）")
    void columnMissingMessageReachesTheOperatorOnCreate() {
        when(couponService.create(any())).thenThrow(new IllegalStateException(
                SmsCouponDiscountWriter.NO_DISCOUNT_COLUMN_MESSAGE));

        CommonResult result = controller.add(new SmsCouponParam());

        assertEquals(500, result.getCode(), "要回 code:500（业务失败）而不是裸 HTTP 500");
        assertTrue(result.getMessage().contains("discount 列"), "原话要在，实得：" + result.getMessage());
        assertTrue(result.getMessage().contains("ai-marketing-discount-change-order"),
                "还得指到该执行哪份件，实得：" + result.getMessage());
    }

    @Test
    @DisplayName("批159 判据②：改券被「两条腿」拒 ⇒ 同样原话带出（批158 那条拒就发生在这条链上）")
    void twoLeggedMessageReachesTheOperatorOnUpdate() {
        when(couponService.update(eq(66L), any())).thenThrow(new IllegalStateException(
                SmsCouponDiscountWriter.TWO_LEGGED_MESSAGE));

        CommonResult result = controller.update(66L, new SmsCouponParam());

        assertEquals(500, result.getCode());
        assertTrue(result.getMessage().contains("已经在按折扣算钱"), "实得：" + result.getMessage());
        assertTrue(result.getMessage().contains("抵扣金额会被静默忽略"),
                "要说清为什么填了不生效（否则运营只会反复提交），实得：" + result.getMessage());
    }

    @Test
    @DisplayName("批159 判据③：阳性对照 —— 正常建券照旧 code:200 + data=影响行数（否则①②是恒真）")
    void happyPathStillSucceeds() {
        when(couponService.create(any())).thenReturn(1);
        when(couponService.update(anyLong(), any())).thenReturn(1);

        assertEquals(200, controller.add(new SmsCouponParam()).getCode());
        assertEquals(1, controller.update(66L, new SmsCouponParam()).getData());
    }

    @Test
    @DisplayName("批159 判据④：⛔ 只接 IllegalStateException —— 别的异常必须穿透（把 catch 放宽成 Exception 就红）")
    void otherExceptionsAreNotSwallowed() {
        when(couponService.create(any())).thenThrow(new IllegalArgumentException("坏参数"));
        when(couponService.update(anyLong(), any())).thenThrow(new RuntimeException("真 bug"));

        assertThrows(IllegalArgumentException.class, () -> controller.add(new SmsCouponParam()));
        assertThrows(RuntimeException.class, () -> controller.update(66L, new SmsCouponParam()));
    }
}
