package com.dev.mall.portal.ops.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.order.service.OmsPortalOrderService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * 内部运维触发口：手动触发一轮<b>超时关单扫描</b>。
 *
 * <p>这条能力原先只有 {@code OmsPortalOrderDevOpsController#cancelTimeOutOrder} 一个入口，
 * 而它整类 {@code @ConditionalOnProperty(mall.order.dev-endpoints.enabled=true)} 只随
 * application-dev.yml 启用，生产环境没有这个口，运维想手动扫一遍只能等定时器。本接口把它转正为受控入口。
 *
 * <p>受控机制全部复用既有组件，不新造凭据：路径在 {@code /internal/**} 下，
 * {@code InternalAuthInterceptor} 自动要求 {@code X-Mall-Internal-Token}；整类
 * {@code @ConditionalOnProperty(mall.ops.enabled=true)}，开关关闭时路由不注册（404 语义）。
 * 与同目录的 {@code InternalOpsPayQueryController} 同形。
 *
 * <p>它是<b>写口</b>（会真关单），语义完全复用 {@code OmsPortalOrderService#cancelTimeOutOrder()}：
 * 逐单 {@code REQUIRES_NEW} + {@code status 0→4} 的条件更新（CAS），一单账实不符只回滚它自己。
 * 本口不新增任何业务判断、不改取消规则、不做批量无条件置位；返回值就是"这一轮真关掉了几单"
 * （0 也是正常结果：没有超时单）。
 *
 * <p>支持可选的 {@code batch_limit}（1~500）做有界扫描：有界只改"本轮取几单"
 * （{@code PortalOrderDao.xml#getTimeOutOrders} 的可选 {@code LIMIT}），不改取消语义；
 * 请求体缺省时退回全量扫描。批量扫描没有单个订单目标，因此不套用订单粒度的
 * {@code ops_lock_execution_auth} 存储过程（其入参含 {@code p_order_id} 且逐项核对），
 * 受控仍靠 {@code /internal/**} 前缀门 + {@code mall.ops.enabled} 开关两层把关。
 *
 * <p>动作注册 ≠ 允许执行：运维动作注册表里 {@code run_timeout_cancel_sweep} 的 {@code enabled}
 * 仍由该动作自己的安全验收决定，本接口转正不代表它默认可用。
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
    public CommonResult<Integer> timeoutCancel(@RequestBody(required = false) Map<String, Object> body) {
        // batch_limit（1~500）来自运维动作注册表 run_timeout_cancel_sweep.params_schema 的声明：
        // 体里有 => 本轮有界扫描（最多关这么多单，其余留待下一轮）；体里没有 => 沿用全扫语义。
        Integer batchLimit = null;
        if (body != null && body.get("batch_limit") != null) {
            Object raw = body.get("batch_limit");
            int parsed;
            try {
                parsed = (raw instanceof Number) ? ((Number) raw).intValue() : Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                return CommonResult.validateFailed("batch_limit 必须是整数");
            }
            if (parsed < 1 || parsed > 500) {
                return CommonResult.validateFailed("batch_limit 必须在 1~500 之间");
            }
            batchLimit = parsed;
        }
        Integer count = portalOrderService.cancelTimeOutOrder(batchLimit);
        return CommonResult.success(count, "已取消超时订单 " + count + " 单");
    }
}
