package com.dev.mall.admin.shared.client;

import com.dev.mall.common.api.CommonResult;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Map;

/**
 * 评价 AI 相关内部接口的 Feign 客户端（后台页面要触发重分析，而那些接口挂在 {@code /internal/**} 下）。
 *
 * <p>为什么不把这些接口直接开给浏览器：它们每次都会真实调用模型（有成本）且要等 28~50 秒。内部接口由
 * {@code X-Mall-Internal-Token} 保护，该内部凭据只能待在服务端 —— 交给浏览器等于把内部凭据发出去。
 * 所以浏览器调用的是 mall-admin 自己那个<strong>带登录态</strong>的异步代理接口
 * （{@code POST /comment/{id}/ai-reanalyze}），由本客户端在服务端转调 mall-portal。
 *
 * <p>{@code contextId} 是必需的：项目里已有 {@link PortalRefundClient} 也指向 {@code mall-portal}，
 * 两个同名 {@code @FeignClient} 不区分 contextId 会在启动期撞 {@code FeignClientSpecification} 的 bean 名
 * （{@code BeanDefinitionOverrideException}）。同一提供者的多个客户端各自建子上下文，是官方推荐做法。
 *
 * <p>凭据头的注入复用 {@link PortalRefundFeignConfig}（不在方法上手写请求头 —— 漏配一个方法
 * 就会得到一个没有凭据的内部调用）。Feign 经服务发现<strong>直连提供者、不经过网关</strong>，
 * 所以这条凭据头必须自己带。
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
     * 起草一条评价的<strong>商家回复建议</strong>。mall-portal 侧是同步实现（等一个完整模型往返，
     * mall-ai 那一头最长 45 秒，所以这条 Feign 的读超时不能低于它），且<strong>不写库</strong> ——
     * 返回的只是给运营预览、复制走的一段文本。
     */
    @RequestMapping(value = "/internal/comment-ai/reply-suggestion/{id}", method = RequestMethod.POST)
    CommonResult<Map<String, Object>> replySuggestion(@PathVariable("id") Long id);
}
