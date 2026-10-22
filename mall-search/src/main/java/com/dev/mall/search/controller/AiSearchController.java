package com.dev.mall.search.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.search.domain.AiSearchResult;
import com.dev.mall.search.service.AiSearchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * AI 检索接口：在 ES 商品检索之上叠加 AI 参与的排序与召回。
 *
 * <p>为什么路径是类级根上的 {@code /aiSearch} 而不是挂在 {@code /esProduct/} 下：它不是"ES 商品管理"
 * （那部分接口的语义是索引读写）的一部分，而且网关白名单 {@code /mall-search/esProduct/search/**} 只覆盖该前缀 ——
 * 挂进去会变成只有登录态才打得开，与游客可搜的定位冲突。
 *
 * <p>契约与 {@code EsProductController#search} 对齐：同样是 200 + 商品列表，差别只有排序来源、
 * 一个 {@code fallback} 标记位和响应头里的降级/追踪标识。搜索页可以用同一套渲染逻辑处理两条路径。
 *
 * <p>只读：这里没有 {@code @Transactional}、没有写操作，只读 pms 索引与 mall-ai。
 */
@Controller
@Tag(name = "AiSearchController", description = "AI 混合检索（A2）")
public class AiSearchController {

    @Autowired
    private AiSearchService aiSearchService;

    @Operation(summary = "AI 检索（下游不可用时就地回落 BM25，永不 5xx）")
    @Parameter(name = "corpus", description = "语料面：product（默认）| faq | comment。非商品面无本机回落物，降级时返回空 list",
            in = ParameterIn.QUERY, schema = @Schema(type = "string", defaultValue = "product"))
    @Parameter(name = "pageNum", in = ParameterIn.QUERY, schema = @Schema(type = "integer", defaultValue = "1"))
    @Parameter(name = "pageSize", in = ParameterIn.QUERY, schema = @Schema(type = "integer", defaultValue = "10"))
    @RequestMapping(value = "/aiSearch", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<AiSearchResult> aiSearch(@RequestParam String query,
                                                 @RequestParam(required = false) String corpus,
                                                 @RequestParam(required = false, defaultValue = "1") Integer pageNum,
                                                 @RequestParam(required = false, defaultValue = "10") Integer pageSize,
                                                 @RequestHeader(value = "X-AI-Ticket", required = false) String ticket,
                                                 HttpServletResponse response) {
        AiSearchResult result = aiSearchService.search(query, corpus, ticket, pageNum, pageSize);
        if (result.isFallback()) {
            // 降级信息同时通过响应头和结果字段表达（两者同义）：有的前端场景只读响应头
            response.setHeader(AiSearchService.FALLBACK_HEADER, "true");
        }
        if (result.getTraceId() != null) {
            response.setHeader(AiSearchService.TRACE_HEADER, result.getTraceId());
        }
        return CommonResult.success(result);
    }
}
