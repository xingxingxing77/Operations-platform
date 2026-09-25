package com.dev.mall.portal.dao;

import com.dev.mall.portal.domain.CommentOrderItem;
import org.apache.ibatis.annotations.Param;

/**
 * 评价相关自定义 SQL（参照 UmsMemberReceiveAddressDao 风格）。
 * 列表与审核走 MBG 的 PmsCommentMapper，这里只做 MBG 覆盖不到的两件事。
 */
public interface PortalCommentDao {

    /**
     * 取订单项用于可评价校验：必须属于当前会员，且订单已支付未取消未删除
     */
    CommentOrderItem selectOrderItemForComment(@Param("orderItemId") Long orderItemId,
                                               @Param("memberId") Long memberId);

    int countByOrderItem(@Param("orderItemId") Long orderItemId);

    /**
     * 评价聚合（批30 N-2）。🔴 只算 {@code show_status = 1} 那部分；
     * 没有可展示评价时 {@code commentCount} 为 0，由服务层翻成「回 null」（契约判据⑦：无数据不许读成 0 分差评）。
     */
    com.dev.mall.portal.domain.CommentSummary selectSummary(@Param("productId") Long productId);
}
