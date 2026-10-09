package com.dev.mall.feign;

import com.dev.mall.common.api.CommonResult;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Map;

/**
 * A5 重分析口的 Feign 客户端（后台页面要触发一次重分析，而那个口是 `/internal/**` 的内部口）。
 *
 * <p>为什么不把这个口直接开给浏览器：它每次都**真的花模型的钱**且要等 28~50 s。内部口由
 * {@code X-Mall-Internal-Token} 守（D41），那把凭据只能待在服务端 —— 交给浏览器就等于把内部凭据发出去。
 * ⇒ 浏览器打的是 mall-admin 自己那枚**带登录态**的异步代理（{@code POST /comment/{id}/ai-reanalyze}），
 * 由本客户端在服务端转调 portal。
 *
 * <p>🔴 {@code contextId} 是必需的：本仓已有 {@link PortalRefundClient} 也叫 {@code mall-portal}，
 * 两个同名 {@code @FeignClient} 不区分 contextId 会撞 {@code FeignClientSpecification} 的 bean 名
 * （启动期 `BeanDefinitionOverrideException`）。同一提供者的多个客户端各自建子上下文，是官方推荐做法。
 *
 * <p>凭据头的注入复用 {@link PortalRefundFeignConfig}（⛔ 不在方法上手写请求头 —— 漏一个参数就是一个
 * 没有凭据的内部接口）。⚠️ Feign 经服务发现**直连提供者、不过网关**，所以这条头必须自己带。
 */
@FeignClient(name = "mall-portal", contextId = "portalCommentAi", configuration = PortalRefundFeignConfig.class)
public interface PortalCommentAiClient {

    /**
     * 重跑一条评价的 AI 分析。portal 侧是**同步**实现（等一个完整的模型往返），
     * 所以调用方必须放在后台线程上（见 {@code CommentAiReanalysisService}）。
     */
    @RequestMapping(value = "/internal/comment/{id}/reanalyze", method = RequestMethod.POST)
    CommonResult<Map<String, Object>> reanalyze(@PathVariable("id") Long id);

    /**
     * 批259 · 起草一条评价的**商家回复建议**。portal 侧是同步实现（等一个完整模型往返，
     * mall-ai 那一头最长 45 s ⇒ 这条 Feign 的读超时不能低于它），且 🔴 **零写库** ——
     * 回的就是给运营看一眼、复制走的一段文本。
     */
    @RequestMapping(value = "/internal/comment-ai/reply-suggestion/{id}", method = RequestMethod.POST)
    CommonResult<Map<String, Object>> replySuggestion(@PathVariable("id") Long id);
}
