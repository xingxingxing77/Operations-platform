package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.service.OmsPortalOrderService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * MallOps 受控触发口：**超时关单扫描**（MO-M11 工单 11-5「把 dev-only 的入口转正」）。
 *
 * <p>原先这条能力只有一个入口 —— {@code OmsPortalOrderDevOpsController#cancelTimeOutOrder}，而它整类
 * {@code @ConditionalOnProperty(mall.order.dev-endpoints.enabled=true)} ⇒ **只在 application-dev.yml 存在**：
 * 线上没有这个口，运维/triage 想手动扫一遍没有受控入口（只能等定时器）。本口把它转正。
 *
 * <p>🔴 受控的那一半靠**既有**机制，不新造凭据：路径落在 {@code /internal/**} ⇒
 * {@code InternalAuthInterceptor} 自动要求 {@code X-Mall-Internal-Token}；整类
 * {@code @ConditionalOnProperty(mall.ops.enabled=true)} ⇒ 门控关闭时路由不注册（404 语义）。
 * 与同目录的 {@code InternalOpsPayQueryController} 同形。
 *
 * <p>🔴 它是**写口**（会真关单），语义**完全复用**既有 {@code OmsPortalOrderService#cancelTimeOutOrder()}：
 * 逐单 {@code REQUIRES_NEW} + {@code status 0→4} 的条件更新（CAS），一单账实不符只回滚它自己。
 * ⛔ 本口**不新增任何业务判断**、⛔ 不改取消规则、⛔ 不做批量无条件置位；返回的就是「这一轮真关掉了几单」
 * （0 亦是正常结果：没有超时单）。
 *
 * <p>⛔ 注册 ≠ 允许执行：注册表里 {@code run_timeout_cancel_sweep} 的 {@code enabled} 仍由该动作
 * 自己的安全验收决定（09 §3 边界④「dev-only 触发口转正前 ⛔ 标可用」）。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsOrderMaintenanceController",
        description = "MallOps 超时关单受控触发口（内部接口，服务间调用）")
@RequestMapping("/internal/ops/orders")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsOrderMaintenanceController {

    @Autowired
    private OmsPortalOrderService portalOrderService;

    /** 触发一轮超时关单扫描；返回本轮真正关闭的单数（条件更新拿到 0 行的单不计入） */
    @Operation(summary = "超时关单扫描（受控触发，内部接口）")
    @RequestMapping(value = "/timeout-cancel", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> timeoutCancel() {
        Integer count = portalOrderService.cancelTimeOutOrder();
        return CommonResult.success(count, "已取消超时订单 " + count + " 单");
    }
}
