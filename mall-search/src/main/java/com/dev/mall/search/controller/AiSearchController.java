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
 * AI 检索口（M4 A2.1 的 Java 侧，判据⑤-5/⑤-3）。
 *
 * <p><b>为什么路径是类级根上的 {@code /aiSearch} 而不是 {@code /esProduct/aiSearch}</b>：这个口不是
 * 「ES 商品管理」的一部分（那棵树的语义是索引读写），而且它落在网关白名单
 * {@code /mall-search/esProduct/search/**} 之外 —— 挂进去会变成只有后台登录态才打得开（见 docs/api/search.md §8）。
 *
 * <p>🔴 契约与 {@code EsProductController#search} 的一致性：<b>同样的 200 + 商品列表</b>，
 * 差别只有「谁给的排序」与一个 {@code fallback} 位 + 响应头。搜索页因此可以一套渲染器吃两条路径。
 *
 * <p>⛔ 这里没有 {@code @Transactional}、没有写操作：这个口只读 pms 索引与 mall-ai。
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
            // 头与字段同义、同时给：前端有的场景只看头（B-F6 的降级标识就是读它）
            response.setHeader(AiSearchService.FALLBACK_HEADER, "true");
        }
        if (result.getTraceId() != null) {
            response.setHeader(AiSearchService.TRACE_HEADER, result.getTraceId());
        }
        return CommonResult.success(result);
    }
}
