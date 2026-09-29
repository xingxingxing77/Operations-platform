package com.dev.mall.service;

/**
 * A5 重分析的**异步代理**（后台页面 → mall-admin → portal 的内部口）。
 *
 * <p>为什么是异步：portal 侧那次重分析要等一个完整的模型往返（当前读超时 50 s，实测 28~50 s）。
 * 让浏览器的请求挂在那儿等，既会把网关/前端的超时拖爆，也会让"点了没反应"变成默认体验。
 * ⇒ 本服务只做一件事：**提交即返回**，真正的调用在后台单线程上跑。
 *
 * <p>⛔ 它不返回分析结果 —— 结果落在 `pms_comment.ai_*` 六列上，前端靠轮询列表看那六列翻没翻。
 * 这也是为什么列表必须带出那六列（同一批的另一半）。
 */
public interface CommentAiReanalysisService {

    /**
     * 提交一次重分析。
     *
     * @return {@code true} = 已受理（后台线程去跑）；{@code false} = **未受理**（队列已满/非法 id）
     *         —— 调用方必须把 false 如实报给前端，⛔ 不许吞掉（"提交了"与"排队排不上"是两件事）。
     */
    boolean submit(Long commentId);
}
