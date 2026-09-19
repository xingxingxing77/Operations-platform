package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.domain.OmsOrderReturnApplyParam;
import com.dev.mall.portal.service.AlipayRefundService;
import com.dev.mall.portal.service.OmsPortalOrderReturnApplyService;
import com.dev.mall.portal.service.UmsMemberService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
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
    @Autowired
    private AlipayRefundService alipayRefundService;
    @Autowired
    private UmsMemberService memberService;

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

    @Operation(summary = "发起退款（需 alipay.refund.enabled 且申请已处理完成）")
    @RequestMapping(value = "/{id}/refund", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult refund(@PathVariable Long id) {
        UmsMember member = memberService.getCurrentMember();
        return CommonResult.success(alipayRefundService.refund(id, member == null ? null : member.getUsername()));
    }
}
