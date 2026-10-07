package com.dev.mall.portal.domain;

import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 批239 · P-42（G-2 的第二把读口）：一条「可以评价、但还没评价」的订单商品行。
 *
 * <p>🔴 判据同源：哪些行算"可评价"由 {@code PortalCommentDao.xml} 里那段
 * {@code <sql id="commentablePredicate">} 唯一决定 —— 提交评价时校验用的是它，这份列表用的也是它，
 * ⛔ 不许在 Java 侧再抄一份条件（抄一份就多一处会与"提交口实际放行范围"漂移的地方）。
 *
 * <p>只回买家自己那一单能看见的列（与商详/购物车同源），⛔ 不带收件人姓名/手机/地址（那是另一档隐私面）。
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
    /** 订单状态（1~3 才可评价，由谓词保证；回出来给前端显示"待收货/待发货"这类标签） */
    private Integer orderStatus;
    /** 下单时间，排序键 */
    private Date orderCreateTime;
}
