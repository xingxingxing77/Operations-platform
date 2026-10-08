package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.service.PmsSkuStockService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * SKU 的<b>显式删除</b>入口（批22，接批15 的行为收窄：「提交里少一行」从此不再被误当成删除请求）。
 *
 * <p>挂在 {@code /internal/} 前缀下 = 由 mall-common 的 {@code InternalAuthConfig} 统一要
 * {@code X-Mall-Internal-Token}，与 {@code StockReconcileController} 同一个理由：不靠人记得逐端点登记。
 *
 * <p>🔴 但浏览器调不到它 —— 内部凭据是服务间的密钥，不能进前端产物（{@code mall-admin-web} 的
 * {@code apis/returnApply.ts} 里已写着这条口径）。所以「明确说删」在页面上走的是
 * {@code DELETE /sku/delete/{pid}/{skuId}}，两条路由共用 {@link PmsSkuStockService#deleteSku} 同一段守卫，
 * 差别只在「谁有资格调」。取舍与代价记在 {@code docs/decisions.md}（D52）。
 */
@Controller
@Hidden
@Tag(name = "InternalProductSkuController", description = "SKU 显式删除（内部接口）")
@RequestMapping("/internal/product")
public class InternalProductSkuController {

    @Autowired
    private PmsSkuStockService skuStockService;

    @Operation(summary = "删除商品下的单条 SKU；在途锁定或账面异常的行会被拒")
    @RequestMapping(value = "/{pid}/sku/{skuId}", method = RequestMethod.DELETE)
    @ResponseBody
    public CommonResult<Integer> deleteSku(@PathVariable Long pid, @PathVariable Long skuId) {
        return CommonResult.success(skuStockService.deleteSku(pid, skuId));
    }
}
