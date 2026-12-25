package com.dev.mall.admin.merchant.product.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.admin.product.dto.PmsProductQueryParam;
import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.admin.merchant.product.service.MerchantProductService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 商家面商品接口（B-MT2 / 接口清单 M2-01~M2-07）：列表、详情、创建、更新、上下架、删除、简表。
 *
 * <p>所有入口的归属来自 {@link MerchantContext}，请求体/查询参数里的 merchantId 不参与过滤或归属写入；
 * 资源不属于当前商家统一 404（由 {@code MerchantHttpStatusAdvice} 把 body code 落成 HTTP 状态）。
 */
@Controller
@Tag(name = "MerchantProductController", description = "商家商品管理")
@RequestMapping("/merchant/product")
@MerchantScoped
public class MerchantProductController {

    @Autowired
    private MerchantProductService merchantProductService;

    @Operation(summary = "商家商品列表")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsProduct>> list(@ParameterObject PmsProductQueryParam queryParam,
                                                     @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                     @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        Long merchantId = MerchantContext.require().getMerchantId();
        List<PmsProduct> list = merchantProductService.listProducts(merchantId, queryParam, pageSize, pageNum);
        return CommonResult.success(CommonPage.restPage(list));
    }

    @Operation(summary = "商家商品编辑信息")
    @RequestMapping(value = "/updateInfo/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<PmsProductResult> getUpdateInfo(@PathVariable Long id) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(merchantProductService.getUpdateInfo(merchantId, id));
    }

    @Operation(summary = "商家创建商品（归属强制取当前商家）")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult create(@RequestBody PmsProductParam productParam) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantProductService.create(merchantId, productParam);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }

    @Operation(summary = "商家更新自己的商品（不可改归属商家）")
    @RequestMapping(value = "/update/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable Long id, @RequestBody PmsProductParam productParam) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantProductService.update(merchantId, id, productParam);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }

    @Operation(summary = "商家批量上下架自己的商品")
    @RequestMapping(value = "/update/publishStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updatePublishStatus(@RequestParam("ids") List<Long> ids,
                                            @RequestParam("publishStatus") Integer publishStatus) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantProductService.updatePublishStatus(merchantId, ids, publishStatus);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }

    @Operation(summary = "商家批量软删除/恢复自己的商品")
    @RequestMapping(value = "/update/deleteStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateDeleteStatus(@RequestParam("ids") List<Long> ids,
                                           @RequestParam("deleteStatus") Integer deleteStatus) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantProductService.updateDeleteStatus(merchantId, ids, deleteStatus);
        return count > 0 ? CommonResult.success(count) : CommonResult.failed();
    }

    @Operation(summary = "商家商品简表（下拉用）")
    @RequestMapping(value = "/simpleList", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsProduct>> simpleList(@RequestParam(value = "keyword", required = false) String keyword) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(merchantProductService.listSimple(merchantId, keyword));
    }
}
