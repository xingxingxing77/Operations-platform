package com.dev.mall.portal.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 订单状态计数的<b>行</b>（批30 N-4）：一条 {@code GROUP BY status} 的结果，服务侧再摊成六个键。
 *
 * <p>⚪ 为什么不直接用 {@code countByExample} 打六次：那正好复刻前端现在的兜底
 * （{@code apis/order.ts} 打 5 次 {@code list?status=N&pageSize=1} 取 total），这条口的意义就是"一次问完"。
 */
@Data
@Schema(title = "OrderStatusCountRow", description = "status + 该状态的订单数")
public class OrderStatusCountRow {

    @Schema(title = "订单状态：0待付款 1待发货 2已发货 3已完成 4已关闭 5无效订单")
    private Integer status;

    @Schema(title = "该状态的未删除订单数")
    private Integer cnt;
}
