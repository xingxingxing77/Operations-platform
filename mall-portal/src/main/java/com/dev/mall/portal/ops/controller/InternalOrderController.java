package com.dev.mall.portal.ops.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.ai.dto.AiOrderView;
import com.dev.mall.portal.order.dto.OmsOrderDetail;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.List;

/**
 * 订单的内部只读接口，供智能客服服务（mall-ai）取数。
 *
 * <p>挂在 {@code /internal/} 前缀下，由 {@code InternalAuthConfig} 统一校验 {@code X-Mall-Internal-Token}。
 *
 * <p>授权边界：本接口不做会员登录态校验（服务间调用没有登录态），因此 {@code memberId} 是入参。
 * 唯一正确的调用方式是 mall-ai 从票据中解出 memberId 再传入；绝不能把用户请求里的 member_id
 * 原样透传进来，否则任何人都能借本接口读到他人的订单。
 *
 * <p>出参是 {@link AiOrderView} 的最小投影（不含收货人姓名/电话/地址）：这份数据会进 LLM 的 prompt，
 * 出站内容按「够不够回答问题」裁剪。状态文案由服务端给出，不让模型去猜 0/1/2/3/4 的含义。
 */
@Controller
@Hidden
@Tag(name = "InternalOrderController", description = "订单的只读口（A3 智能客服取数用）")
@RequestMapping("/internal/order")
public class InternalOrderController {

    @Autowired
    private OmsPortalOrderService orderService;

    /** 分页返回某会员订单的最小投影，会员 id 必须由 mall-ai 从票据中解出后传入。 */
    @Operation(summary = "按会员 id 分页读订单（内部接口：需 X-Mall-Internal-Token；memberId 必须来自票）")
    @RequestMapping(value = "/query", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<AiOrderView>> query(
            @RequestParam Long memberId,
            @RequestParam(required = false, defaultValue = "-1") Integer status,
            @RequestParam(required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(required = false, defaultValue = "5") Integer pageSize) {
        CommonPage<OmsOrderDetail> page = orderService.listForMember(memberId, status, pageNum, pageSize);
        List<AiOrderView> views = new ArrayList<>();
        if (page.getList() != null) {
            for (OmsOrderDetail detail : page.getList()) {
                views.add(AiOrderView.of(detail, detail.getOrderItemList()));
            }
        }
        CommonPage<AiOrderView> out = new CommonPage<>();
        out.setPageNum(page.getPageNum());
        out.setPageSize(page.getPageSize());
        out.setTotal(page.getTotal());
        out.setTotalPage(page.getTotalPage());
        out.setList(views);
        return CommonResult.success(out);
    }
}
