package com.dev.mall.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.dto.PmsCommentWithAi;

import java.util.List;
import java.util.Map;

/**
 * 商品评价审核管理Service
 */
public interface PmsCommentService {

    /** 分页查评价。🔴 结果类比 {@code PmsComment} **多带 A5 的六列**（列表页要靠它分"未分析/已分析/分析坏"）。 */
    CommonPage<PmsCommentWithAi> list(Long productId, Integer showStatus, Integer pageSize, Integer pageNum);

    /**
     * 批172 · 多一个品牌维度的过滤位（{@code brandId} 为 null 时与 {@link #list} 逐字同结果）。
     * 为什么要按品牌筛：后台品牌行的「查看评价」跳过来要有落点，而评价表没有品牌列 —— 见 DAO XML 那条 EXISTS。
     */
    CommonPage<PmsCommentWithAi> list(Long productId, Integer showStatus, Long brandId, Integer pageSize, Integer pageNum);

    int updateShowStatus(Long id, Integer showStatus);

    /** 商品维度的评价分析聚合（A5 的 pros/cons 计数，FA4 面板读）。 */
    List<Map<String, Object>> aiAspects(Long productId);
}
