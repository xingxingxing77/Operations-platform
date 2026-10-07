package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.domain.ConfirmOrderResult;
import com.dev.mall.portal.domain.OmsOrderDetail;
import com.dev.mall.portal.domain.OrderParam;
import com.dev.mall.portal.service.OmsPortalOrderService;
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
 * 订单管理Controller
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
        // 批30 N-7：请求头可空。没带 = 与改前行为逐字一致（H5 现在就不带），带 = 同人同键 120s 内只成一单
        Map<String, Object> result = portalOrderService.generateOrder(orderParam, idempotencyKey);
        return CommonResult.success(result, "下单成功");
    }

    /**
     * 批30 N-6：结算试算。🔴 这是<b>新开端点</b>，没去改 {@code generateConfirmOrder} 的既有形状（H5 在打它），
     * 也没把金额算法在两处各写一遍——两个端点共用 {@code calcAmountOf} 那一段。
     */
    @Operation(summary = "结算试算（含优惠券与积分抵扣后的应付）")
    @RequestMapping(value = "/calcAmount", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<com.dev.mall.portal.domain.OrderAmountVo> calcAmount(@RequestBody OrderParam orderParam) {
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
                                                   // 批239 · P-42（G-18）：按订单号筛（LIKE）。不传 = 与改前逐字同行为；
                                                   // 🔴 只收窄"当前登录会员自己的单"，归属仍取自登录态，⛔ 不接受 memberId 入参
                                                   @RequestParam(required = false) String keyword) {
        CommonPage<OmsOrderDetail> orderPage = portalOrderService.list(status,pageNum,pageSize,keyword);
        return CommonResult.success(orderPage);
    }

    /**
     * 批30 N-4：订单角标一次问完（前端原来的兜底是打 5 次 {@code /list?status=N&pageSize=1} 取 total）。
     * 挂 {@code /order/**}（要登录段）⇒ 零新增网关放行。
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

    @Operation(summary = "用户确认收货")
    @RequestMapping(value = "/confirmReceiveOrder", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult confirmReceiveOrder(Long orderId) {
        portalOrderService.confirmReceiveOrder(orderId);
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
