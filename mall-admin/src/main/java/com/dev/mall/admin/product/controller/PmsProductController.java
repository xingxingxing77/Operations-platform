package com.dev.mall.admin.product.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.admin.product.dto.PmsProductQueryParam;
import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.admin.product.service.PmsProductService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 商品管理后台接口：商品的创建、编辑、分页查询、按名称/货号模糊查询，
 * 以及审核、上下架、推荐、新品、删除等状态的批量变更。
 *
 * <p>写操作统一返回受影响行数，0 行视为失败；商品转移两个接口刻意例外：
 * 转移 0 行（商品已在目标分类）是合法终态，按成功返回以保证重复提交幂等。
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
        // 特意不分页：单件商品的核验记录只有个位数条，分页参数只会让前端多一次往返。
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
     * 分类页「转移商品」按钮：把源分类下的商品整体移到目标分类。
     *
     * <p>刻意不沿用上面那族「count&gt;0 否则 failed」的写法：重复提交同一对参数时源分类下已无商品，
     * 转移 0 行是合法结果（幂等），返回 failed 会把重试变成报错。
     * 参数校验失败时把 {@link IllegalArgumentException} 的原始消息原样透传给调用方，
     * 不替换成笼统的"参数错误"，方便直接定位是哪个分类有问题。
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
     * 商品「价检操作日志」：update 改价（市场价/销售价/赠积分/积分限额）时记录的 old→new 变更行。
     * 与核验记录同一条约定：商品不存在时返回空表、按 create_time 倒序、不分页。
     */
    @Operation(summary = "某商品的价检操作日志（按时间倒序；商品不存在 ⇒ 空表）")
    @RequestMapping(value = "/operateLog/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<java.util.List<com.dev.mall.model.PmsProductOperateLog>> operateLogs(
            @PathVariable("productId") Long productId) {
        return CommonResult.success(productService.listOperateLogs(productId));
    }

    /**
     * 商品列表「批量操作→转移到分类」（按勾选的 ids）：与按整分类转移互补的按 ids 形态。
     * 返回 0 行表示勾选商品已在目标分类（幂等回放），仍按成功返回，不返回 failed；
     * 参数校验失败的原始消息原样透传给调用方。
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
