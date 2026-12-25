package com.dev.mall.admin.inventory.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.inventory.dto.StockAnomalyRow;
import com.dev.mall.admin.product.service.PmsSkuStockService;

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
 * SKU 库存账面的<strong>只读</strong>对账入口。
 *
 * <p>挂在 {@code /internal/} 前缀下而不是 {@code /product/...} 的原因：mall-admin 自身没有登录鉴权
 * （各服务未统一加鉴权是已知待修项），而 mall-common 的 {@code InternalAuthConfig}
 * 对 {@code /internal/**} 统一要求 {@code X-Mall-Internal-Token}；放在该前缀下即可自动获得守卫，
 * 不需要每个接口记得单独登记。这条守卫本身在 {@code StockReconcileIT} 中有断言。
 *
 * <p>这个控制器只提供 GET 接口：刻意<b>不提供</b>“后台直接修改锁定库存”的能力。
 * {@code lock_stock} 只由下单/支付/取消三处带守卫的 SQL 修改，修正账面走手工 SQL 处理
 * （种子库 sku 98 的 {@code -24}、sku 102 的 {@code -8} 是历史上无守卫 SQL 留下的数据，
 * 保留原值，由本只读接口暴露问题，不清洗）。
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
