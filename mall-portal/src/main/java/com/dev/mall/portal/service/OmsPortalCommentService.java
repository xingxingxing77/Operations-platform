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

    /**
     * 商品评价聚合（批30 N-2）：条数 / 均分 / 好评率 / 带图数，只算 {@code show_status=1}。
     * 🔴 没有可展示评价时回 {@code null} 而不是 0（契约判据⑦：0 分与"没人评过"是两回事）。
     */
    com.dev.mall.portal.domain.CommentSummary summary(Long productId);
}
