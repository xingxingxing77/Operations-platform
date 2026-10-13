package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.portal.domain.PmsPortalProductDetail;
import com.dev.mall.portal.domain.PmsProductCategoryNode;
import com.dev.mall.portal.service.PmsPortalProductService;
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
 * 前台商品管理Controller
 */
@Controller
@Tag(name = "PmsPortalProductController", description = "前台商品管理")
@RequestMapping("/product")
public class PmsPortalProductController {

    @Autowired
    private PmsPortalProductService portalProductService;
    @Autowired
    private com.dev.mall.portal.service.OmsPortalCommentService commentService;

    @Operation(summary = "商品评价聚合（条数/均分/好评率/带图数）；没有评价时 data 为 null 而不是 0")
    @RequestMapping(value = "/commentSummary/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<com.dev.mall.portal.domain.CommentSummary> commentSummary(@PathVariable Long productId) {
        // 批30 N-2：故意挂在 /product/**（网关已匿名放行这一段）⇒ 零新增放行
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
                                                       // 批341 · 台账 E 段 pageNum 基线：门户侧全程 1 基（PageHelper + 入参守卫「pageNum 必须从 1 开始」），
                                                       // 但改前这里的默认值是 0 ⇒ 省掉 pageNum 的调用会经 PageHelper 打成空页（total 有值、list 空）。
                                                       // ⛔ ES 侧（/esProduct/search）是刻意 0 基、两前端各自换算（PC esPageParams / H5 首页省参）——语义别来"统一"。
                                                       @RequestParam(required = false, defaultValue = "1") Integer pageNum,
                                                       @RequestParam(required = false, defaultValue = "5") Integer pageSize,
                                                       @RequestParam(required = false, defaultValue = "0") Integer sort,
                                                       @RequestParam(required = false) java.math.BigDecimal minPrice,
                                                       @RequestParam(required = false) java.math.BigDecimal maxPrice) {
        // 批30 N-11：两个新参数都是可选 ⇒ H5 现有的打法不受影响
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
