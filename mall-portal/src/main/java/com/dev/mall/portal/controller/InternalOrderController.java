package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.domain.AiOrderView;
import com.dev.mall.portal.domain.OmsOrderDetail;
import com.dev.mall.portal.service.OmsPortalOrderService;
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
 * 订单的**内部只读**口（A3 智能客服取数用）。
 *
 * <p>为什么要有它：`java_client` 原来那 5 个只读口全是商品/检索面，**没有一个能读订单**，
 * 而 A3 的「我的订单怎么还没到」必须真读到单才叫回答了问题。挂 {@code /internal/} 前缀
 * ⇒ 由 `InternalAuthConfig` 统一要 {@code X-Mall-Internal-Token}（D41）。
 *
 * <p>🔴 **授权边界**：本口不做登录态校验（服务间调用没有会员登录态），所以 {@code memberId} 是参数。
 * 唯一正确的调用方式 = **mall-ai 从票里解出 memberId 再传**；⛔ 绝不许把用户请求里的 member_id 直传进来。
 * 这与 `plan/08` 批74 判据里那条「故意在参数里塞 A 的 member_id，响应仍只有 B 那份」是同一道边界的两半。
 *
 * <p>🔴 出参是 {@link AiOrderView} 的**最小投影**（不含收货人姓名/电话/地址）：这份数据进 LLM 的 prompt，
 * 出站内容按"够不够回答问题"裁剪。状态文案由服务端给（⛔ 不让模型猜 0/1/2/3/4）。
 */
@Controller
@Hidden
@Tag(name = "InternalOrderController", description = "订单的只读口（A3 智能客服取数用）")
@RequestMapping("/internal/order")
public class InternalOrderController {

    @Autowired
    private OmsPortalOrderService orderService;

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
