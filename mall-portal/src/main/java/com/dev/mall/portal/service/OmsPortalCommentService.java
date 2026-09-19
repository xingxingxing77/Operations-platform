package com.dev.mall.portal.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.domain.CommentCreateParam;

/**
 * 商品评价服务
 */
public interface OmsPortalCommentService {

    /**
     * 提交评价。会员身份、昵称、头像一律服务端取
     */
    PmsComment create(CommentCreateParam param);

    /**
     * 按商品分页查看已通过审核的评价
     */
    CommonPage<PmsComment> list(Long productId, Integer pageSize, Integer pageNum);
}
