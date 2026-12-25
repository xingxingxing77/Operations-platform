package com.dev.mall.portal.comment.dto;

import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 一条「可以评价、但还没评价」的订单商品行，用于买家侧的待评价列表。
 *
 * <p>哪些行算「可评价」由 {@code PortalCommentDao.xml} 中的
 * {@code <sql id="commentablePredicate">} 唯一决定：提交评价时的校验与这份列表查询共用同一段 SQL。
 * 不要在 Java 侧再复制一份判断条件——多抄一份就多一处会与提交接口实际放行范围漂移的地方。
 *
 * <p>只返回买家自己订单可见的列（与商品详情/购物车同源），不包含收件人姓名、手机号、地址等隐私字段。
 */
@Getter
@Setter
public class PendingCommentItem {
    /** = {@code oms_order_item.id}，提交评价时 CommentCreateParam.orderItemId 要回填的就是它 */
    private Long orderItemId;
    private Long orderId;
    private String orderSn;
    private Long productId;
    private String productName;
    private String productPic;
    private String productAttribute;
    private Integer productQuantity;
    private BigDecimal productPrice;
    /** 订单状态（1~3 才可评价，由 commentablePredicate 条件保证；返回给前端显示"待收货/待发货"这类标签） */
    private Integer orderStatus;
    /** 下单时间，排序键 */
    private Date orderCreateTime;
}
