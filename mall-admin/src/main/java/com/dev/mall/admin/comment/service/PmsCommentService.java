package com.dev.mall.admin.comment.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.admin.comment.dto.PmsCommentWithAi;

import java.util.List;
import java.util.Map;

/**
 * 商品评价审核管理Service
 */
public interface PmsCommentService {

    /** 分页查评价。结果类型比 {@code PmsComment} 多带六个 AI 分析列（列表页靠它区分"未分析/已分析/分析坏"）。 */
    CommonPage<PmsCommentWithAi> list(Long productId, Integer showStatus, Integer pageSize, Integer pageNum);

    /**
     * 比 {@link #list} 多一个品牌维度的过滤位（{@code brandId} 为 null 时与 {@link #list} 结果完全相同）。
     * 为什么要按品牌筛：后台品牌行的「查看评价」跳转过来要有落地页，而评价表没有品牌列
     * —— 由 DAO XML 里的 EXISTS 子查询关联实现。
     */
    CommonPage<PmsCommentWithAi> list(Long productId, Integer showStatus, Long brandId, Integer pageSize, Integer pageNum);

    /** 更新评价的显示状态。 */
    int updateShowStatus(Long id, Integer showStatus);

    /** 商品维度的评价分析聚合（pros/cons 议点计数，供分析面板读取）。 */
    List<Map<String, Object>> aiAspects(Long productId);
}
