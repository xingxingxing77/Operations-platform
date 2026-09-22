package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.portal.service.OmsPortalOrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 订单运维入口的返回值可观测性（缺陷 {@code T-25附带}：{@code cancelTimeOutOrder} 曾恒回 {@code success(null)}，
 * 调用方拿不到本轮到底关了几单 —— 服务层明明返回 {@code Integer}，是控制器把它丢掉了）。
 * 零容器、零 Spring 上下文：只钉「控制器不把 service 的返回值扔掉」这一条。
 */
class OmsPortalOrderDevOpsControllerTest {

    private OmsPortalOrderDevOpsController controllerWith(OmsPortalOrderService service) {
        OmsPortalOrderDevOpsController controller = new OmsPortalOrderDevOpsController();
        ReflectionTestUtils.setField(controller, "portalOrderService", service);
        return controller;
    }

    @Test
    @DisplayName("超时取消把服务层关闭的单单数原样带回 data（改前是恒 null）")
    void cancelTimeOutOrderReturnsClosedOrderCount() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        when(service.cancelTimeOutOrder()).thenReturn(3);

        CommonResult<?> result = controllerWith(service).cancelTimeOutOrder();

        assertThat(result.getCode()).isEqualTo(ResultCode.SUCCESS.getCode());
        assertThat(result.getData()).isEqualTo(3);
    }

    /**
     * 阳性对照：0 单也必须回传数字 0，不能因为「没有可关的」又退回 null ——
     * null 与 0 对调用方是两件事：前者是「没执行/不可观测」，后者是「执行了且一单没关」。
     */
    @Test
    @DisplayName("阳性对照：本轮零单也回传 0 而不是 null（null 与 0 语义不同）")
    void zeroClosedOrdersIsStillObservable() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        when(service.cancelTimeOutOrder()).thenReturn(0);

        CommonResult<?> result = controllerWith(service).cancelTimeOutOrder();

        assertThat(result.getData()).isNotNull().isEqualTo(0);
    }
}
