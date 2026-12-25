package com.dev.mall.portal.comment.dao;

import com.dev.mall.portal.comment.dto.CommentOrderItem;
import org.apache.ibatis.annotations.Param;

/**
 * 评价相关自定义 SQL（参照 UmsMemberReceiveAddressDao 风格）。
 * 列表与审核走 MBG 的 PmsCommentMapper，这里只收录 MBG 覆盖不到的查询。
 */
public interface PortalCommentDao {

    /**
     * 取订单项用于可评价校验：必须属于当前会员，且订单已支付未取消未删除
     */
    CommentOrderItem selectOrderItemForComment(@Param("orderItemId") Long orderItemId,
                                               @Param("memberId") Long memberId);

    /** 统计订单项已有的评价条数，用于判断是否已评价过。 */
    int countByOrderItem(@Param("orderItemId") Long orderItemId);

    /**
     * 待评价订单项列表。与 {@link #selectOrderItemForComment} 共用
     * {@code PortalCommentDao.xml} 里的 {@code commentablePredicate}（“能不能评价”只有一份定义），
     * 再叠加一条“这条订单项还没评过”。分页由服务层的 PageHelper 负责。
     */
    java.util.List<com.dev.mall.portal.comment.dto.PendingCommentItem> selectPendingOrderItems(@Param("memberId") Long memberId);

    /**
     * 我的评价列表（含未过审的记录，让买家看得见“审核中”状态）。
     * memberId 必须来自登录会话，不能取自请求参数；SQL 不返回 {@code member_ip}。
     */
    java.util.List<com.dev.mall.model.PmsComment> selectByMember(@Param("memberId") Long memberId);

    /**
     * 商品评价聚合，只统计 {@code show_status = 1} 的评价。
     * 没有可展示评价时 {@code commentCount} 为 0，服务层据此返回 null（无数据不能被读成“0 分差评”）。
     */
    com.dev.mall.portal.comment.dto.CommentSummary selectSummary(@Param("productId") Long productId);
}
