package com.dev.mall.portal.order.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.order.dto.ConfirmOrderResult;
import com.dev.mall.portal.order.dto.OmsOrderDetail;
import com.dev.mall.portal.order.dto.OrderParam;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 会员端订单接口：确认单生成、下单、结算试算、取消、收货、删除与查询。
 *
 * <p>所有操作只针对当前登录会员自己的订单，归属一律取自登录态，不接受前端传入 memberId。
 */
@Controller
@Tag(name = "OmsPortalOrderController", description = "订单管理")
@RequestMapping("/order")
public class OmsPortalOrderController {
    @Autowired
    private OmsPortalOrderService portalOrderService;

    @Operation(summary = "根据购物车信息生成确认单信息")
    @RequestMapping(value = "/generateConfirmOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<ConfirmOrderResult> generateConfirmOrder(@RequestBody List<Long> cartIds) {
        ConfirmOrderResult confirmOrderResult = portalOrderService.generateConfirmOrder(cartIds);
        return CommonResult.success(confirmOrderResult);
    }

    @Operation(summary = "根据购物车信息生成订单")
    @RequestMapping(value = "/generateOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult generateOrder(@RequestBody OrderParam orderParam,
                                      @RequestHeader(value = "X-Mall-Order-Idem", required = false) String idempotencyKey) {
        // 幂等键可空：不带头时与原行为一致；带头时同一会员同一键 120 秒内只生成一单
        Map<String, Object> result = portalOrderService.generateOrder(orderParam, idempotencyKey);
        return CommonResult.success(result, "下单成功");
    }

    /**
     * 结算试算：不落库，返回含优惠券与积分抵扣后的应付金额。
     *
     * <p>刻意不改 {@code generateConfirmOrder} 的既有返回形状（H5 已在消费它）；
     * 金额算法与确认单生成共用服务层同一处实现，避免两处各写一遍产生漂移。
     */
    @Operation(summary = "结算试算（含优惠券与积分抵扣后的应付）")
    @RequestMapping(value = "/calcAmount", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<com.dev.mall.portal.order.dto.OrderAmountVo> calcAmount(@RequestBody OrderParam orderParam) {
        return CommonResult.success(portalOrderService.calcAmount(orderParam));
    }

    @Operation(summary = "取消单个超时订单")
    @RequestMapping(value = "/cancelOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult cancelOrder(Long orderId) {
        //不校验归属的话，任何会员都能把他人待付订单投进延时取消队列
        portalOrderService.checkOrderOwner(orderId);
        portalOrderService.sendDelayMessageCancelOrder(orderId);
        return CommonResult.success(null);
    }

    @Operation(summary = "按状态分页获取用户订单列表")
    @Parameter(name = "status", description = "订单状态：-1->全部；0->待付款；1->待发货；2->已发货；3->已完成；4->已关闭",
            in = ParameterIn.QUERY, schema = @Schema(type = "integer",defaultValue = "-1",allowableValues = {"-1","0","1","2","3","4"}))
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsOrderDetail>> list(@RequestParam Integer status,
                                                   @RequestParam(required = false, defaultValue = "1") Integer pageNum,
                                                   @RequestParam(required = false, defaultValue = "5") Integer pageSize,
                                                   // 按订单号模糊筛（LIKE）；不传时与原行为一致，
                                                   // 只会收窄当前登录会员自己的订单，归属仍取自登录态，不接受 memberId 入参
                                                   @RequestParam(required = false) String keyword) {
        CommonPage<OmsOrderDetail> orderPage = portalOrderService.list(status,pageNum,pageSize,keyword);
        return CommonResult.success(orderPage);
    }

    /**
     * 按状态统计当前会员的订单数，供前端角标一次取齐（替代逐状态各查一次列表取 total 的旧做法）。
     *
     * <p>挂在需要登录的 {@code /order/**} 下，不需要为它新增网关放行规则。
     */
    @Operation(summary = "按状态统计当前会员的订单数（all/unpaid/unshipped/received/done/closed）")
    @RequestMapping(value = "/statusCount", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<java.util.Map<String, Integer>> statusCount() {
        return CommonResult.success(portalOrderService.statusCount());
    }

    @Operation(summary = "根据ID获取订单详情")
    @RequestMapping(value = "/detail/{orderId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsOrderDetail> detail(@PathVariable Long orderId) {
        OmsOrderDetail orderDetail = portalOrderService.detail(orderId);
        return CommonResult.success(orderDetail);
    }

    @Operation(summary = "用户取消订单")
    @RequestMapping(value = "/cancelUserOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult cancelUserOrder(Long orderId) {
        portalOrderService.cancelOrder(orderId);
        return CommonResult.success(null);
    }

    @Operation(summary = "用户确认收货（存量订单；新订单请按子单确认）")
    @RequestMapping(value = "/confirmReceiveOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult confirmReceiveOrder(Long orderId) {
        portalOrderService.confirmReceiveOrder(orderId);
        return CommonResult.success(null);
    }

    @Operation(summary = "会员按子单确认收货")
    @RequestMapping(value = "/confirmReceiveSubOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult confirmReceiveSubOrder(@RequestParam Long subOrderId) {
        portalOrderService.confirmReceiveSubOrder(subOrderId);
        return CommonResult.success(null);
    }

    @Operation(summary = "用户删除订单")
    @RequestMapping(value = "/deleteOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult deleteOrder(Long orderId) {
        portalOrderService.deleteOrder(orderId);
        return CommonResult.success(null);
    }
}
