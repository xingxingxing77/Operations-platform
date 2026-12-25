package com.dev.mall.portal.order.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 订单运维接口的返回值测试：控制器必须把服务层的返回值原样带回，而不是丢掉。
 *
 * <p>背景：{@code cancelTimeOutOrder} 曾固定返回 {@code success(null)}，调用方无法知道本轮实际关闭了几单；
 * 服务层本身返回 {@code Integer}（本轮关闭的订单数），是控制器把它丢弃了。
 * 无容器、无 Spring 上下文，只验证控制器这一层的透传行为。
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
     * 对照组：关闭 0 单时也必须回传数字 0，不能因为"没有可关的"又退回 null。
     * null 与 0 对调用方含义不同：前者是"未执行或结果不可观测"，后者是"执行了且一单没关"。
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
