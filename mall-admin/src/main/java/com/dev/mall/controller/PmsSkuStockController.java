package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.service.PmsSkuStockService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * sku库存Controller
 */
@Controller
@Tag(name = "PmsSkuStockController", description = "sku商品库存管理")
@RequestMapping("/sku")
public class PmsSkuStockController {
    @Autowired
    private PmsSkuStockService skuStockService;

    @Operation(summary = "根据商品编号及编号模糊搜索sku库存")
    @RequestMapping(value = "/{pid}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsSkuStock>> getList(@PathVariable Long pid, @RequestParam(value = "keyword",required = false) String keyword) {
        List<PmsSkuStock> skuStockList = skuStockService.getList(pid, keyword);
        return CommonResult.success(skuStockList);
    }
    @Operation(summary = "批量更新库存信息")
    @RequestMapping(value ="/update/{pid}",method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable Long pid,@RequestBody List<PmsSkuStock> skuStockList){
        int count = skuStockService.update(pid,skuStockList);
        if(count>0){
            return CommonResult.success(count);
        }else{
            return CommonResult.failed();
        }
    }

    /**
     * 后台商品页「删掉这一条规格」按钮走这里（批22）。与 {@code /update/{pid}} 同一档暴露面
     * （mall-admin 自身没有登录鉴权，那是 {@code T-13} 的既有未修项，本条不新增类别、也不在这里顺手修）；
     * 内部凭据那一版在 {@code DELETE /internal/product/{pid}/sku/{id}}，两段共用同一条守卫。
     */
    @Operation(summary = "显式删除单条 SKU（批22：删除按钮不再靠『提交里少一行』表达）")
    @RequestMapping(value = "/delete/{pid}/{skuId}", method = RequestMethod.DELETE)
    @ResponseBody
    public CommonResult<Integer> deleteSku(@PathVariable Long pid, @PathVariable Long skuId) {
        int count = skuStockService.deleteSku(pid, skuId);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }
}
