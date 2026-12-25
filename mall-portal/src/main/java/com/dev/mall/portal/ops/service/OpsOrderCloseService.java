package com.dev.mall.portal.ops.service;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 已支付订单的关闭服务：把订单按 CAS 方式更新为 {@code status=4}（已关闭）。
 *
 * <p>前置条件由调用方保证（退款已到终态）。本服务只做「订单状态」这一件事：
 * 不释放库存锁、不退券、不冲正积分 —— 那三件事分别由
 * {@code reconcile_stock_lock_ledger} / {@code return_coupon_by_order} / {@code reconcile_member_integration} 负责。
 *
 * <p>也不复用 {@code OmsPortalOrderService#cancelOrder}：那条链只处理待支付订单，
 * 且会在同一事务里顺带做库存/券/积分释放。
 */
public interface OpsOrderCloseService {

    /** 关闭订单。幂等：订单已是状态 4 时直接返回 {@code IDEMPOTENT_SKIP}，不做任何变更。 */
    Outcome close(OrderCloseRequest request);

    /** 请求体：只有 {@code order_id} 与 {@code expect_status} 两项；目标状态不由调用方指定，恒为 4。 */
    class OrderCloseRequest {
        // 外部契约用 snake_case（order_id/expect_status），Java 字段是 camelCase；本工程未开启全局
        //    SNAKE_CASE 命名策略，必须逐字段显式 @JsonProperty 才能绑定上（与 OpsReconcileService.Request 写法一致）
        @JsonProperty("order_id")
        private Long orderId;
        @JsonProperty("expect_status")
        private Integer expectStatus;

        public Long getOrderId() {
            return orderId;
        }

        public void setOrderId(Long orderId) {
            this.orderId = orderId;
        }

        public Integer getExpectStatus() {
            return expectStatus;
        }

        public void setExpectStatus(Integer expectStatus) {
            this.expectStatus = expectStatus;
        }
    }

    /** 结果：{@code result} 取值为 {@code CLOSED}（已关闭）或 {@code IDEMPOTENT_SKIP}（幂等跳过）。 */
    class Outcome {
        public final String result;
        public final Long orderId;
        public final Integer orderStatus;
        public final boolean changed;

        public Outcome(String result, Long orderId, Integer orderStatus, boolean changed) {
            this.result = result;
            this.orderId = orderId;
            this.orderStatus = orderStatus;
            this.changed = changed;
        }
    }
}
