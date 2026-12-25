package com.dev.mall.portal.comment.dto;

import lombok.Getter;
import lombok.Setter;

/**
 * 可评价校验所需的订单项事实
 */
@Getter
@Setter
public class CommentOrderItem {
    private Long orderItemId;
    private Long orderId;
    private Long productId;
    private String productName;
    private String productAttribute;
    private Integer orderStatus;
    private Integer deleteStatus;
}
