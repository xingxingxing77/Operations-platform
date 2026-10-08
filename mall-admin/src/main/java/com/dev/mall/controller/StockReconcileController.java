package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.StockAnomalyRow;
import com.dev.mall.service.PmsSkuStockService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;

/**
 * SKU 账面的**只读**对账入口（批15 拍板 #5）。
 *
 * <p>为什么挂在 {@code /internal/} 前缀下而不是 {@code /product/...}：mall-admin 里没有登录鉴权
 * （{@code T-13} 记着的「各服务自己没加鉴权」是已知未修项），而 mall-common 的 {@code InternalAuthConfig}
 * 对 {@code /internal/**} 统一要 {@code X-Mall-Internal-Token} ⇒ 放这个前缀下，"哪些内部接口没被守卫"
 * 就不需要靠人记得登记。这条守卫本身在 {@code StockReconcileIT} 里有断言。
 *
 * <p>🔴 这个控制器只有 GET：本仓刻意<b>不提供</b>「后台直接改锁定库存」的能力。
 * {@code lock_stock} 只由下单/支付/取消三处带守卫的 SQL 动，改账面走手工 SQL 并由用户处置
 * （种子库 sku 98 的 {@code -24}、sku 102 的 {@code -8} 是改前无守卫 SQL 的一手证据，不清洗）。
 */
@Controller
@Hidden
@Tag(name = "StockReconcileController", description = "SKU 账面只读对账（内部接口）")
@RequestMapping("/internal/stock")
public class StockReconcileController {

    @Autowired
    private PmsSkuStockService skuStockService;

    @Operation(summary = "列出账面已坏的 SKU 行（lock_stock<0 或可售量<0），只读")
    @RequestMapping(value = "/anomalies", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<StockAnomalyRow>> anomalies(
            @RequestParam(value = "limit", required = false, defaultValue = "200") Integer limit) {
        return CommonResult.success(skuStockService.anomalies(limit));
    }
}
