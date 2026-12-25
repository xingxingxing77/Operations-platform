package com.dev.mall.admin.aftersale.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.aftersale.dto.OmsOrderReturnApplyResult;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyArbitrateParam;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyQueryParam;
import com.dev.mall.admin.order.dto.OmsUpdateStatusParam;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsRefundSideEffectFailLog;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.admin.aftersale.service.OmsOrderReturnApplyService;
import com.dev.mall.admin.auth.service.UmsAdminService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 订单退货申请管理：后台对会员退货申请的分页查询、详情、删除、状态修改与发起退款。
 */
@Controller
@Tag(name = "OmsOrderReturnApplyController", description = "订单退货申请管理")
@RequestMapping("/returnApply")
public class OmsOrderReturnApplyController {
    @Autowired
    private OmsOrderReturnApplyService returnApplyService;
    @Autowired
    private UmsAdminService adminService;

    @Operation(summary = "分页查询退货申请")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsOrderReturnApply>> list(@ParameterObject OmsReturnApplyQueryParam queryParam,
                                                              @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                              @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        List<OmsOrderReturnApply> returnApplyList = returnApplyService.list(queryParam, pageSize, pageNum);
        return CommonResult.success(CommonPage.restPage(returnApplyList));
    }

    @Operation(summary = "批量删除申请")
    @RequestMapping(value = "/delete", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult delete(@RequestParam("ids") List<Long> ids) {
        int count = returnApplyService.delete(ids);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "获取退货申请详情")
    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult getItem(@PathVariable Long id) {
        OmsOrderReturnApplyResult result = returnApplyService.getItem(id);
        return CommonResult.success(result);
    }

    @Operation(summary = "修改申请状态")
    @RequestMapping(value = "/update/status/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateStatus(@PathVariable Long id, @RequestBody OmsUpdateStatusParam statusParam) {
        int count = returnApplyService.updateStatus(id, statusParam);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    /**
     * 发起退款。退款是资损动作，发起权与「审核退货申请」同侧（都在后台），
     * 因此 C 端会员自助退款那条入口已删除，避免会员自行触发资损。
     *
     * <p>实际执行仍在 mall-portal：支付通道凭据只配置在那一处，这里经 Feign 内部接口转调。
     * 需要后台登录态（本服务所有接口都在 Sa-Token 后台会话之后），操作人用户名作为审计字段传过去。
     */
    @Operation(summary = "发起退款（需 alipay.refund.enabled 且申请已处理完成）")
    @RequestMapping(value = "/{id}/refund", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<PortalRefundResult> refund(@PathVariable Long id) {
        UmsAdmin admin = adminService.getCurrentAdmin();
        return CommonResult.success(returnApplyService.refund(id, admin == null ? null : admin.getUsername()));
    }

    @Operation(summary = "平台仲裁（A5-02：商家已拒绝且会员已申诉/未超时；通过则触发退款）")
    @RequestMapping(value = "/{id}/arbitrate", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<PortalRefundResult> arbitrate(@PathVariable Long id,
                                                       @RequestBody(required = false) OmsReturnApplyArbitrateParam param) {
        return CommonResult.success(returnApplyService.arbitrate(id, param));
    }

    @Operation(summary = "退款副作用失败账列表（B-MT5）")
    @RequestMapping(value = "/side-effect-fail/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<OmsRefundSideEffectFailLog>> sideEffectFailList(
            @RequestParam(value = "status", defaultValue = "0") Integer status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return CommonResult.success(returnApplyService.listSideEffectFailLogs(status, limit));
    }

    @Operation(summary = "重试单条退款副作用失败记录（B-MT5）")
    @RequestMapping(value = "/side-effect-fail/{id}/retry", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> retrySideEffectFail(@PathVariable Long id) {
        return CommonResult.success(returnApplyService.retrySideEffectFailLog(id));
    }

}
