package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.PmsProductParam;
import com.dev.mall.dto.PmsProductQueryParam;
import com.dev.mall.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.service.PmsProductService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 商品管理Controller
 */
@Controller
@Tag(name = "PmsProductController", description = "商品管理")
@RequestMapping("/product")
public class PmsProductController {
    @Autowired
    private PmsProductService productService;

    @Operation(summary = "创建商品")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult create(@RequestBody PmsProductParam productParam) {
        int count = productService.create(productParam);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "根据商品id获取商品编辑信息")
    @RequestMapping(value = "/updateInfo/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<PmsProductResult> getUpdateInfo(@PathVariable Long id) {
        PmsProductResult productResult = productService.getUpdateInfo(id);
        return CommonResult.success(productResult);
    }

    @Operation(summary = "更新商品")
    @RequestMapping(value = "/update/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable Long id, @RequestBody PmsProductParam productParam) {
        int count = productService.update(id, productParam);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "查询商品")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsProduct>> getList(@ParameterObject PmsProductQueryParam productQueryParam,
                                                        @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                        @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        List<PmsProduct> productList = productService.list(productQueryParam, pageSize, pageNum);
        return CommonResult.success(CommonPage.restPage(productList));
    }

    @Operation(summary = "根据商品名称或货号模糊查询")
    @RequestMapping(value = "/simpleList", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsProduct>> getList(String keyword) {
        List<PmsProduct> productList = productService.list(keyword);
        return CommonResult.success(productList);
    }

    @Operation(summary = "批量修改审核状态")
    @RequestMapping(value = "/update/verifyStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateVerifyStatus(@RequestParam("ids") List<Long> ids,
                                           @RequestParam("verifyStatus") Integer verifyStatus,
                                           @RequestParam("detail") String detail) {
        int count = productService.updateVerifyStatus(ids, verifyStatus, detail);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "批量上下架")
    @RequestMapping(value = "/update/publishStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updatePublishStatus(@RequestParam("ids") List<Long> ids,
                                            @RequestParam("publishStatus") Integer publishStatus) {
        int count = productService.updatePublishStatus(ids, publishStatus);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "批量推荐商品")
    @RequestMapping(value = "/update/recommendStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateRecommendStatus(@RequestParam("ids") List<Long> ids,
                                              @RequestParam("recommendStatus") Integer recommendStatus) {
        int count = productService.updateRecommendStatus(ids, recommendStatus);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "批量设为新品")
    @RequestMapping(value = "/update/newStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateNewStatus(@RequestParam("ids") List<Long> ids,
                                        @RequestParam("newStatus") Integer newStatus) {
        int count = productService.updateNewStatus(ids, newStatus);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "某商品的核验记录（按核验时间倒序；商品不存在 ⇒ 空表）")
    @RequestMapping(value = "/vertifyRecord/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<java.util.List<com.dev.mall.model.PmsProductVertifyRecord>> vertifyRecords(
            @PathVariable("productId") Long productId) {
        // 批173 · 「核验详情」按钮的数据落点。⛔ 这里不做分页：单件商品的核验记录条数是个位数，
        //         分页参数只会让前端多一次往返（真要分页时另立一批，⛔ 现在不要预支）。
        return CommonResult.success(productService.listVertifyRecords(productId));
    }

    @Operation(summary = "批量修改删除状态")
    @RequestMapping(value = "/update/deleteStatus", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateDeleteStatus(@RequestParam("ids") List<Long> ids,
                                           @RequestParam("deleteStatus") Integer deleteStatus) {
        int count = productService.updateDeleteStatus(ids, deleteStatus);
        if (count > 0) {
            return CommonResult.success(count);
        } else {
            return CommonResult.failed();
        }
    }

    /**
     * 批175 · 分类页「转移商品」按钮：把源分类下的商品整体移到目标分类。
     *
     * <p>守卫那句原话要递到调用方（批159/172 同一口径），⛔ 不许翻译成"参数错误"。
     * 🔴 刻意**不**照抄上面那族「count&gt;0 否则 failed」：回放同一对参数时源下已无商品，
     * 0 行是**合法终态**（幂等），回 failed 会把重试变成报错。守卫拒绝走 {@code failed(原话)}。
     */
    @Operation(summary = "商品转移：把源分类下的商品整体移到目标分类（幂等，0 行也算成功）")
    @RequestMapping(value = "/update/productCategory", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult transferProductCategory(@RequestParam("sourceCategoryId") Long sourceCategoryId,
                                                @RequestParam("targetCategoryId") Long targetCategoryId) {
        try {
            return CommonResult.success(productService.transferProductCategory(sourceCategoryId, targetCategoryId));
        } catch (IllegalArgumentException e) {
            return CommonResult.failed(e.getMessage());
        }
    }

    /**
     * 批178 · 商品「价检操作日志」：update 改价（市场价/销售价/赠积分/积分限额）时记的 old→new 行。
     * 口径同核验记录（批173）：商品不存在 ⇒ 空表、按 create_time 倒序、⛔ 不分页。
     */
    @Operation(summary = "某商品的价检操作日志（按时间倒序；商品不存在 ⇒ 空表）")
    @RequestMapping(value = "/operateLog/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<java.util.List<com.dev.mall.model.PmsProductOperateLog>> operateLogs(
            @PathVariable("productId") Long productId) {
        return CommonResult.success(productService.listOperateLogs(productId));
    }

    /**
     * 批180 · 商品列表「批量操作→转移到分类」（按勾选 ids）：批175 整类形态之外的按 ids 形态。
     * 守卫原话递调用方（批159/172 同口径）；0 行 = 勾选商品已在目标分类（幂等回放），⛔ 回 success 不回 failed。
     */
    @Operation(summary = "按 ids 批量转移商品到目标分类（幂等，0 行也算成功）")
    @RequestMapping(value = "/update/productCategoryByIds", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult transferProductCategoryByIds(@RequestParam("ids") List<Long> ids,
                                                     @RequestParam("categoryId") Long categoryId) {
        try {
            return CommonResult.success(productService.transferProductCategoryByIds(ids, categoryId));
        } catch (IllegalArgumentException e) {
            return CommonResult.failed(e.getMessage());
        }
    }
}
