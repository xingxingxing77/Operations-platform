package com.dev.mall.portal.order.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 只给本地/联调环境开的订单运维入口。两者都是「系统级写操作挂在会员接口上」：
 * paySuccess 不校验任何支付凭证就能把待付订单置为已支付并真实扣库存，
 * cancelTimeOutOrder 一次扫描并关闭全站超时订单。所以整条映射默认不注册，
 * 需要 mall.order.dev-endpoints.enabled=true 才存在（仅 application-dev.yml 打开）。
 */
@Controller
@Hidden
@Tag(name = "OmsPortalOrderDevOpsController", description = "订单模拟支付与超时取消（仅 dev 开放）")
@RequestMapping("/order")
@ConditionalOnProperty(name = "mall.order.dev-endpoints.enabled", havingValue = "true")
public class OmsPortalOrderDevOpsController {
    @Autowired
    private OmsPortalOrderService portalOrderService;

    @Operation(summary = "模拟支付成功（不校验支付凭证，仅 dev）")
    @RequestMapping(value = "/paySuccess", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult paySuccess(@RequestParam Long orderId, @RequestParam Integer payType) {
        portalOrderService.checkOrderOwner(orderId);
        // 模拟支付的事件来源固定标记为 dev-ops，便于与真实支付的记录区分开（来源由入口自带）
        Integer count = portalOrderService.paySuccess(orderId, payType,
                com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_DEV_OPS);
        return CommonResult.success(count, "支付成功");
    }

    @Operation(summary = "自动取消超时订单（全站级，仅 dev）")
    @RequestMapping(value = "/cancelTimeOutOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult cancelTimeOutOrder() {
        Integer count = portalOrderService.cancelTimeOutOrder();
        return CommonResult.success(count, "已取消超时订单 " + count + " 单");
    }
}
