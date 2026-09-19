package com.dev.mall.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.model.PmsComment;

/**
 * 商品评价审核管理Service
 */
public interface PmsCommentService {

    CommonPage<PmsComment> list(Long productId, Integer showStatus, Integer pageSize, Integer pageNum);

    int updateShowStatus(Long id, Integer showStatus);
}
