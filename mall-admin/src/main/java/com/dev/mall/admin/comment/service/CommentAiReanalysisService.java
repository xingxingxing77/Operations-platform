package com.dev.mall.admin.comment.service;

/**
 * 评论 AI 重分析的异步代理（后台页面 → mall-admin → mall-portal 的内部接口）。
 *
 * <p>为什么是异步：mall-portal 侧的重分析要等一次完整的模型往返（读超时 50 秒，实际耗时约 28~50 秒）。
 * 让浏览器的请求一直挂着等，既会撞上网关与前端各自的超时，也会让"点了没反应"成为默认体验，
 * 所以本服务只做一件事：提交即返回，真正的调用在后台单线程上执行。
 *
 * <p>它不返回分析结果：结果写入 {@code pms_comment} 表的 {@code ai_*} 六列，
 * 前端靠轮询列表观察这六列是否更新，这也是列表接口必须带出这六列的原因。
 */
public interface CommentAiReanalysisService {

    /**
     * 提交一次重分析。
     *
     * @return {@code true} = 已受理，由后台线程执行；{@code false} = 未受理（队列已满或评论 id 非法）。
     *         调用方必须把 false 如实报给前端，不允许吞掉："已提交"与"排队失败"是两种不同的结果。
     */
    boolean submit(Long commentId);
}
