package com.dev.mall.search.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.search.config.SearchClientIpResolver;
import com.dev.mall.search.domain.EsHotwordVO;
import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductRelatedInfo;
import com.dev.mall.search.service.EsProductService;
import com.dev.mall.search.service.SearchHotwordService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.List;

/**
 * 搜索商品管理Controller —— **只有读侧**。
 *
 * <p>四个写端点（importAll / delete/{id} / delete/batch / create/{id}）已挪到
 * {@link EsProductInternalController}（类级前缀 {@code /internal/esProduct}）：本类前缀 {@code /esProduct}
 * 不在内部凭据守卫的覆盖面内，写侧留在这里等于「注册了守卫但写侧不在守的东西上」。
 */
@Controller
@Tag(name = "EsProductController", description = "搜索商品管理")
@RequestMapping("/esProduct")
public class EsProductController {
    @Autowired
    private EsProductService esProductService;

    @Autowired
    private SearchHotwordService searchHotwordService;

    @Autowired
    private SearchClientIpResolver clientIpResolver;

    @Operation(summary = "简单搜索")
    @RequestMapping(value = "/search/simple", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<EsProduct>> search(@RequestParam(required = false) String keyword,
                                                      @RequestParam(required = false, defaultValue = "0") Integer pageNum,
                                                      @RequestParam(required = false, defaultValue = "5") Integer pageSize) {
        Page<EsProduct> esProductPage = esProductService.search(keyword, pageNum, pageSize);
        return CommonResult.success(CommonPage.restPage(esProductPage));
    }

    @Operation(summary = "综合搜索、筛选、排序")
    @Parameter(name = "sort", description = "排序字段:0->按相关度；1->按新品；2->按销量；3->价格从低到高；4->价格从高到低", in = ParameterIn.QUERY, schema = @Schema(type = "integer",defaultValue = "0",allowableValues = {"0","1","2","3","4"}))
    @Parameter(name = "minPrice", description = "批30 N-11：价格区间下界（含），只给一端即半开区间", in = ParameterIn.QUERY, schema = @Schema(type = "number"))
    @Parameter(name = "maxPrice", description = "批30 N-11：价格区间上界（含）", in = ParameterIn.QUERY, schema = @Schema(type = "number"))
    @RequestMapping(value = "/search", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<EsProduct>> search(@RequestParam(required = false) String keyword,
                                                      @RequestParam(required = false) Long brandId,
                                                      @RequestParam(required = false) Long productCategoryId,
                                                      @RequestParam(required = false, defaultValue = "0") Integer pageNum,
                                                      @RequestParam(required = false, defaultValue = "5") Integer pageSize,
                                                      @RequestParam(required = false, defaultValue = "0") Integer sort,
                                                      @RequestParam(required = false) BigDecimal minPrice,
                                                      @RequestParam(required = false) BigDecimal maxPrice,
                                                      HttpServletRequest request) {
        Page<EsProduct> esProductPage = esProductService.search(keyword, brandId, productCategoryId, pageNum, pageSize, sort, minPrice, maxPrice);
        //只记综合搜索，/search/simple 不记，否则前端一次搜索会被计两次
        searchHotwordService.record(keyword, clientIpResolver.resolveClientIp(request));
        return CommonResult.success(CommonPage.restPage(esProductPage));
    }

    @Operation(summary = "获取热搜词列表")
    @Parameter(name = "size", description = "返回条数，上限取 search.hotword.top-n", in = ParameterIn.QUERY, schema = @Schema(type = "integer", defaultValue = "10"))
    @RequestMapping(value = "/search/hotwords", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<EsHotwordVO>> hotwords(@RequestParam(required = false, defaultValue = "10") Integer size) {
        return CommonResult.success(searchHotwordService.list(size));
    }

    @Operation(summary = "根据商品id推荐商品")
    @RequestMapping(value = "/recommend/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<EsProduct>> recommend(@PathVariable Long id,
                                                         @RequestParam(required = false, defaultValue = "0") Integer pageNum,
                                                         @RequestParam(required = false, defaultValue = "5") Integer pageSize) {
        Page<EsProduct> esProductPage = esProductService.recommend(id, pageNum, pageSize);
        return CommonResult.success(CommonPage.restPage(esProductPage));
    }

    @Operation(summary = "获取搜索的相关品牌、分类及筛选属性")
    @RequestMapping(value = "/search/relate", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<EsProductRelatedInfo> searchRelatedInfo(@RequestParam(required = false) String keyword) {
        EsProductRelatedInfo productRelatedInfo = esProductService.searchRelatedInfo(keyword);
        return CommonResult.success(productRelatedInfo);
    }
}
