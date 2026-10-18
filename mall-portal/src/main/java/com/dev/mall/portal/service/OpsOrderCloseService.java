package com.dev.mall.portal.service;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * G-1（MO-M12a）：**已支付订单收口**（把订单按目标态 CAS 改成 `status=4` 已关闭）。
 *
 * <p>🔴 这是 M12 跨域工作流的 S5 落点，前置条件由**调用方**保证（S1 退款终态）。
 * 本服务只做「订单状态」这一件事：⛔ 不释放库存锁、⛔ 不退券、⛔ 不冲正积分 ——
 * 那三件分别是 `reconcile_stock_lock_ledger` / `return_coupon_by_order` / `reconcile_member_integration`。
 *
 * <p>⛔ 也不复用 `OmsPortalOrderService#cancelOrder`：那条链只吃待支付单，且在同一事务里顺带做库存/券/积分释放。
 */
public interface OpsOrderCloseService {

    /** 收口（幂等：已是 4 ⇒ {@code IDEMPOTENT_SKIP}）。 */
    Outcome close(OrderCloseRequest request);

    /** 请求体：`{order_id, expect_status}`（⛔ 只此两项；目标态不由调用方指定，恒为 4）。 */
    class OrderCloseRequest {
        // 🔴 契约用 snake_case（`order_id`/`expect_status`），Java 字段是 camelCase ⇒ 逐字段显式
        //    `@JsonProperty`（本仓未开全局 SNAKE_CASE 策略，不显式标注就绑不上 —— 与 `OpsReconcileService.Request` 同族）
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

    /** 结果（`result` ∈ `CLOSED` / `IDEMPOTENT_SKIP`）。 */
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
