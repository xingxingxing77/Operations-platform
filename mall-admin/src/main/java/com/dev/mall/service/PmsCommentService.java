package com.dev.mall.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.model.PmsComment;

import java.util.List;
import java.util.Map;

/**
 * 商品评价审核管理Service
 */
public interface PmsCommentService {

    CommonPage<PmsComment> list(Long productId, Integer showStatus, Integer pageSize, Integer pageNum);

    int updateShowStatus(Long id, Integer showStatus);

    /** 商品维度的评价分析聚合（A5 的 pros/cons 计数，FA4 面板读）。 */
    List<Map<String, Object>> aiAspects(Long productId);
}
