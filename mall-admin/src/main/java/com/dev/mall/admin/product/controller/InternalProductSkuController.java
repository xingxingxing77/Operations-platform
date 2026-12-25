package com.dev.mall.admin.product.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.product.service.PmsSkuStockService;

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
 * SKU 的<b>显式删除</b>入口：把"删一条 SKU"做成独立请求，避免删除只能靠"更新提交里少一行"
 * 隐式表达、从而被误当成漏传。
 *
 * <p>挂在 {@code /internal/} 前缀下，由 mall-common 的 {@code InternalAuthConfig} 统一校验
 * {@code X-Mall-Internal-Token}（与 {@code StockReconcileController} 同一机制，不靠逐端点手工登记）。
 * 内部凭据是服务间密钥，不能进前端产物，所以浏览器调不到它；页面上"明确说删"走的是
 * {@code DELETE /sku/delete/{pid}/{skuId}}，两条路由共用 {@link PmsSkuStockService#deleteSku}
 * 同一段守卫，差别只在谁有资格调用。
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
