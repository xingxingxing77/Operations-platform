package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.domain.OmsOrderReturnApplyParam;
import com.dev.mall.portal.domain.OmsOrderReturnExpressParam;
import com.dev.mall.portal.domain.PortalReturnApplyItem;
import com.dev.mall.portal.service.OmsPortalOrderReturnApplyService;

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
 * 申请退货管理Controller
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
     * 批30 N-3：我的售后列表。挂在 {@code /returnApply/**}（要登录段）⇒ 零新增网关放行；
     * 归属只认会话里的会员名，入参里没有 memberUsername 可自报。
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
     * T-48①：会员寄回后填快递公司与物流单号。
     * 填上它，后台才允许对这条申请发起退款（`AlipayRefundServiceImpl.refund` 的那道门读的就是这个字段）。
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

    /*
     * 2026-09-22 删除：C 端自助退款入口 {@code POST /returnApply/{id}/refund}（拍板 D-3，见 docs/decisions.md D41/D42）。
     *
     * 原来这里拿当前登录会员的用户名去和申请单比对，等于把「出钱」这个动作的发起权交给会员自己，
     * 而它应当与「审核退货申请」同侧（后台）。摘除前已复测调用面：C 端仓与后台仓 grep "refund" 均 0 命中，
     * 回归网里也没有用例打这条 HTTP 路径 ⇒ 删除不牵动基线。
     *
     * 恒拒（保留路径但永远返回拒绝）是另一个选项，被否的理由：留着会让后来人分不清它是否仍然有效，
     * 反而更可能被再次接入。
     *
     * 现在的入口是 mall-admin 的 POST /mall-admin/returnApply/{id}/refund，
     * 经内部接口 /internal/returnApply/{id}/refund 转调（凭据校验见 InternalAuthInterceptor）。
     */
}
