package com.dev.mall.portal.aftersale.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.aftersale.dto.OmsOrderReturnApplyParam;
import com.dev.mall.portal.aftersale.dto.OmsOrderReturnExpressParam;
import com.dev.mall.portal.aftersale.dto.PortalReturnApplyItem;
import com.dev.mall.portal.aftersale.service.OmsPortalOrderReturnApplyService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 会员端申请退货管理：提交申请、查看我的售后列表与详情、填写寄回物流。
 */
@Controller
@Tag(name = "OmsPortalOrderReturnApplyController", description = "申请退货管理")
@RequestMapping("/returnApply")
public class OmsPortalOrderReturnApplyController {
    @Autowired
    private OmsPortalOrderReturnApplyService returnApplyService;

    @Operation(summary = "申请退货")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult create(@RequestBody OmsOrderReturnApplyParam returnApply) {
        int count = returnApplyService.create(returnApply);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    /**
     * 我的售后列表。挂在 {@code /returnApply/**}（登录保护路径）下，网关无需新增放行规则；
     * 归属只认会话里的会员名，入参里没有 memberUsername 可自报，会员无法越权查看他人售后。
     */
    @Operation(summary = "我的售后列表（不含 returnPhone）")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<com.dev.mall.common.api.CommonPage<PortalReturnApplyItem>> list(
            @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(returnApplyService.list(pageSize, pageNum));
    }

    @Operation(summary = "退货申请详情（带凭证对象 key；越权读不到）")
    @RequestMapping(value = "/detail/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<PortalReturnApplyItem> detail(@PathVariable Long id) {
        return CommonResult.success(returnApplyService.detail(id));
    }

    /**
     * 会员寄回商品后填写快递公司与物流单号。
     * 填上它，后台才允许对这条申请发起退款（{@code AlipayRefundServiceImpl.refund} 的校验读的就是这个字段）。
     */
    @Operation(summary = "填写退货寄回的物流信息（T-48①：退款前必须非空）")
    @RequestMapping(value = "/{id}/express", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateExpress(@PathVariable Long id, @RequestBody OmsOrderReturnExpressParam param) {
        int count = returnApplyService.updateExpress(id, param);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "会员申诉（仅商家已拒绝且未超时；P5-05）")
    @RequestMapping(value = "/{id}/appeal", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult appeal(@PathVariable Long id) {
        int count = returnApplyService.appeal(id);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    /*
     * C 端自助退款入口 {@code POST /returnApply/{id}/refund} 已删除（经决策：退款发起权应与审核同侧，归后台）。
     *
     * 原来这里拿当前登录会员的用户名去和申请单比对，等于把「出钱」这个动作的发起权交给会员自己，
     * 而它应当与「审核退货申请」同侧（后台）。
     *
     * 恒拒（保留路径但永远返回拒绝）是另一个选项，被否的理由：留着会让后来人分不清它是否仍然有效，
     * 反而更可能被再次接入。
     *
     * 现在的入口是 mall-admin 的 POST /mall-admin/returnApply/{id}/refund，
     * 经内部接口 /internal/returnApply/{id}/refund 转调（凭据校验见 InternalAuthInterceptor）。
     */
}
