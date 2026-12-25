package com.dev.mall.portal.product.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.portal.product.dto.PmsPortalProductDetail;
import com.dev.mall.portal.product.dto.PmsProductCategoryNode;
import com.dev.mall.portal.product.service.PmsPortalProductService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 前台商品查询接口：综合搜索/筛选/排序、分类树、商品详情与评价聚合。
 * 挂在 /product/** 路径段下，网关已对该段匿名放行。
 */
@Controller
@Tag(name = "PmsPortalProductController", description = "前台商品管理")
@RequestMapping("/product")
public class PmsPortalProductController {

    @Autowired
    private PmsPortalProductService portalProductService;
    @Autowired
    private com.dev.mall.portal.comment.service.OmsPortalCommentService commentService;

    @Operation(summary = "商品评价聚合（条数/均分/好评率/带图数）；没有评价时 data 为 null 而不是 0")
    @RequestMapping(value = "/commentSummary/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<com.dev.mall.portal.comment.dto.CommentSummary> commentSummary(@PathVariable Long productId) {
        // 故意挂在 /product/** 下：网关已对该路径段匿名放行，评价聚合无需新增放行规则
        return CommonResult.success(commentService.summary(productId));
    }

    @Operation(summary = "综合搜索、筛选、排序")
    @Parameter(name = "sort", description = "排序字段:0->按相关度；1->按新品；2->按销量；3->价格从低到高；4->价格从高到低",
            in= ParameterIn.QUERY,schema = @Schema(type = "integer",defaultValue = "0",allowableValues = {"0","1","2","3","4"}))
    @RequestMapping(value = "/search", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsProduct>> search(@RequestParam(required = false) String keyword,
                                                       @RequestParam(required = false) Long brandId,
                                                       @RequestParam(required = false) Long productCategoryId,
                                                       // 门户侧分页全程 1 基（PageHelper 与入参守卫都要求 pageNum 从 1 开始）；
                                                       // 改前这里的默认值是 0，调用方省掉 pageNum 会经 PageHelper 翻出空页（total 有值、list 为空）。
                                                       // ES 侧（/esProduct/search）则是刻意 0 基、两个前端各自换算——两边语义不要强行统一。
                                                       @RequestParam(required = false, defaultValue = "1") Integer pageNum,
                                                       @RequestParam(required = false, defaultValue = "5") Integer pageSize,
                                                       @RequestParam(required = false, defaultValue = "0") Integer sort,
                                                       @RequestParam(required = false) java.math.BigDecimal minPrice,
                                                       @RequestParam(required = false) java.math.BigDecimal maxPrice) {
        // 两个新参数都是可选，H5 现有的调用不受影响
        List<PmsProduct> productList = portalProductService.search(keyword, brandId, productCategoryId, pageNum, pageSize, sort, minPrice, maxPrice);
        return CommonResult.success(CommonPage.restPage(productList));
    }

    @Operation(summary = "以树形结构获取所有商品分类")
    @RequestMapping(value = "/categoryTreeList", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsProductCategoryNode>> categoryTreeList() {
        List<PmsProductCategoryNode> list = portalProductService.categoryTreeList();
        return CommonResult.success(list);
    }

    @Operation(summary = "获取前台商品详情")
    @RequestMapping(value = "/detail/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<PmsPortalProductDetail> detail(@PathVariable Long id) {
        PmsPortalProductDetail productDetail = portalProductService.detail(id);
        return CommonResult.success(productDetail);
    }
}
