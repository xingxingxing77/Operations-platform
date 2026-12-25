package com.dev.mall.admin.merchant.product.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.admin.merchant.product.service.MerchantProductService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 商家面 SKU 接口（B-MT2 / 接口清单 M2-08~M2-10）：查询、批量改量、删除单条 SKU。
 *
 * <p>每个入口先按商品归属校验（pid 必须属于当前商家，否则 404），再走既有 SKU 守卫；
 * 跨商家拿 B 的 pid 取不到也改不动 B 的 SKU。
 */
@Controller
@Tag(name = "MerchantSkuController", description = "商家 SKU 库存管理")
@RequestMapping("/merchant/sku")
@MerchantScoped
public class MerchantSkuController {

    @Autowired
    private MerchantProductService merchantProductService;

    @Operation(summary = "商家查询自己商品的 SKU")
    @RequestMapping(value = "/{pid}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsSkuStock>> getList(@PathVariable Long pid,
                                                   @RequestParam(value = "keyword", required = false) String keyword) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(merchantProductService.listSku(merchantId, pid, keyword));
    }

    @Operation(summary = "商家批量更新自己商品的 SKU 库存")
    @RequestMapping(value = "/update/{pid}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable Long pid, @RequestBody List<PmsSkuStock> skuStockList) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantProductService.updateSku(merchantId, pid, skuStockList);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }

    @Operation(summary = "商家显式删除自己商品的单条 SKU")
    @RequestMapping(value = "/delete/{pid}/{skuId}", method = RequestMethod.DELETE)
    @ResponseBody
    public CommonResult<Integer> deleteSku(@PathVariable Long pid, @PathVariable Long skuId) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantProductService.deleteSku(merchantId, pid, skuId);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }
}
