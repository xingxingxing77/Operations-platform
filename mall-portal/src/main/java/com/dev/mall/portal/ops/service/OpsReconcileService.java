package com.dev.mall.portal.ops.service;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 运维受控修复动作的 portal 侧执行入口（订单支付修复动作 {@code reconcile_order_payment} 等）。
 * 本接口只声明契约形状，实现见 {@code OpsReconcileServiceImpl}。
 *
 * <p>契约要点：
 * <ul>
 *   <li>入口 = 内部令牌保护的 {@code POST /internal/ops/reconcile/order-payment}（{@code /internal/**}
 *       前缀由既有 {@code InternalAuthInterceptor} 统一校验，本接口不自建第二套凭据校验）；</li>
 *   <li>执行依据一律取自授权时确定的执行参数（授权步骤返回后冻结的值）——请求体只作入口身份线索，
 *       请求体里的 {@code order_id}/{@code plan_id}/{@code plan_version} 同名字段不得覆盖这些参数；</li>
 *   <li>失败一律整事务回滚、零部分生效；任何失败都不自动重试。</li>
 * </ul>
 */
public interface OpsReconcileService {

    /** 请求体。仅作入口身份线索——真正的执行依据见 {@link #reconcile} 的说明。 */
    class Request {
        // 契约字段用 snake_case（order_id/expect_amount/…），Java 字段是 camelCase，
        // 项目未开全局 SNAKE_CASE 命名策略，必须逐字段显式 @JsonProperty 才绑得上
        @JsonProperty("order_id")
        public Long orderId;
        @JsonProperty("expect_amount")
        public String expectAmount;
        @JsonProperty("plan_id")
        public Long planId;
        @JsonProperty("execution_id")
        public Long executionId;
        @JsonProperty("plan_version")
        public Integer planVersion;
        @JsonProperty("expect_fence")
        public Integer expectFence;
    }

    /** 成功侧结果（HTTP 200 形状：{@code RECONCILED} / {@code IDEMPOTENT_SKIP} / {@code ALREADY_PAID_OTHER}）。 */
    class Outcome {
        public String result;
        public Integer orderStatus;
        public String paymentTime;
        public Boolean stockDeducted;
        /** 与 {@code status} 分离的结论位：不把「他方已完成」记成「本次修复成功」。 */
        public String outcomeCode;
    }

    /**
     * 券归还结果（动作 {@code return_coupon_by_order}）。
     *
     * <p>语义：{@code use_status} 是条件更新，天然幂等；0 行 = 这一单本来没用券或已经退过 = 非异常
     * （运维动作注册表的 {@code recovery_policy} 即如此定义）。
     */
    class CouponOutcome {
        /** {@code RECONCILED}（本次真归还了券）/ {@code NOTHING_TO_RETURN}（0 行 = 无券或已归还，非异常）。 */
        public String result;
        /** 本次实际改动的 {@code sms_coupon_history} 行数。 */
        public Integer returnedRows;
        /** 与 {@code result} 同值，供网关侧读 {@code outcome_code}（形状同上述契约）。 */
        public String outcomeCode;
    }

    /**
     * 执行一次订单支付修复。
     *
     * @param request        请求体（同名字段不得覆盖授权时确定的执行参数）
     * @param idempotencyKey 请求头 {@code X-Mall-Idempotency-Key}，形如 {@code {plan_id}:{action}:{attempt}}；
     *                       实现内以授权步骤返回的 {@code idempotency_key} 为准做回执核验（不用请求头里的字面量）
     */
    Outcome reconcile(Request request, String idempotencyKey);

    /**
     * 执行一次「按订单归还券」（动作 {@code return_coupon_by_order}）。
     *
     * <p>与 {@link #reconcile} 共用同一套授权锁（存储过程 {@code ops_lock_execution_auth}）：执行依据取
     * 冻结参数里的 {@code order_id}，并额外核对冻结的 {@code action} 就是本动作——防止拿着 A 动作的
     * 授权去调 B 动作的端点（与网关侧 {@code EXECUTORS} 分派同向的第二道防线）。
     */
    CouponOutcome returnCoupon(Request request, String idempotencyKey);

    /**
     * 库存锁定账修复结果（动作 {@code reconcile_stock_lock_ledger}）。
     *
     * <p>目标值不由调用方给定（注册表 {@code params_schema} 只声明 {@code sku_id} 入参）：由服务端按
     * 在途占用合计（Σ在途）重算得出。调用方只能指定修哪个 SKU，指定不了修成几——写入接口当初
     * 正是因此被设计成由服务端定目标值，不让外部直改账面。
     */
    class StockLockOutcome {
        /** {@code RECONCILED}（本次真回写了）/ {@code ALREADY_CONSISTENT}（账面已等于在途合计，0 行、非异常）。 */
        public String result;
        public Long skuId;
        /** 本次读到的修改前现值（修改前后差值可复算，对应注册表 {@code verifier} 的核验项）。 */
        public Integer lockStockBefore;
        /** 重算出的在途占用合计（Σ在途），即回写后的账面值。 */
        public Integer inflight;
        public Integer updatedRows;
        /** 与 {@code result} 同值，供网关侧读 {@code outcome_code}（形状同上述契约）。 */
        public String outcomeCode;
    }

    /**
     * 执行一次「库存锁定账修复」（动作 {@code reconcile_stock_lock_ledger}）。
     *
     * <p>与 {@link #reconcile} / {@link #returnCoupon} 不同：本动作没有单订单目标（目标是 sku 行），
     * 因此不套用订单粒度的授权锁 {@code ops_lock_execution_auth}（该存储过程入参含 {@code p_order_id}
     * 且逐项核对）。受控手段 = {@code /internal/**} 前缀校验 + {@code mall.ops.enabled} 开关 +
     * SQL 里对证据行（sku 98/102 的历史脏数据）的硬性拒绝，与 {@code run_timeout_cancel_sweep} 采用同一套受控模式；
     * 理由记录在注册表该动作的 {@code lock_rule}。
     *
     * @param skuId 请求体 {@code sku_id}；{@code null}/&lt;1 ⇒ 409 {@code SKU_ID_REQUIRED|SKU_ID_INVALID}
     */
    StockLockOutcome reconcileStockLockLedger(Long skuId);

    /**
     * 逐单库存偏差复算的一行（动作 {@code reconcile_order_stock_delta} 的只读复算部分）。
     * 一行 = 一个 sku（同单多行同 sku 已合并）。
     */
    class StockDeltaRow {
        public Long skuId;
        /** 本单这几个 sku 的商品量合计。 */
        public Integer quantity;
        /**
         * 本单对该 sku 锁定账的应有贡献：订单未付款且未软删时 = {@code quantity}，
         * 其余情况（已付款/已关闭/已取消/软删除）= 0。这一列才是「逐单」的意义所在：
         * 在途合计只给出一个总数，而运维要回答的是「这个偏差是不是这单造成的」。
         */
        public Integer expectedLockContribution;
        /** 该 sku 的全库在途占用合计（与库存锁定账修复接口用同一条 SQL，两边算出的目标值必然相等）。 */
        public Integer inflight;
        /** 该 sku 行 {@code lock_stock} 现值（行不存在则为 null）。 */
        public Integer lockStock;
        /**
         * {@code inflight - lockStock}；证据行（sku 98/102）与读不到行的情况一律为 null，
         * 表示「对这一行不出结论」——是 null 而不是 0。
         */
        public Integer lockDelta;
        /** sku ∈ {98,102}：这两行的 {@code lock_stock} 负值（-24/-8）是历史上无守卫 SQL 写入留下的一手脏数据证据，
         *  被保护为只读，任何修复动作都不得改动它们。 */
        public Boolean protectedEvidenceRow;
    }

    /** 逐单复算结果（只读，不回写；对应的写入接口见 {@link #repairOrderStockDelta}）。 */
    class StockDeltaOutcome {
        /**
         * {@code CONSISTENT}（每行 delta 都为 0）/ {@code DEVIATION_FOUND}（至少一行非 0）/
         * {@code NO_STOCK_ROWS}（订单存在但没有商品行，对锁定账的贡献恒为 0，本身不是异常）。
         * 证据行不参与这个判定：它们只会被标成 {@code protectedEvidenceRow=true} 且 {@code lockDelta=null}。
         */
        public String result;
        public Long orderId;
        public Integer orderStatus;
        public Integer orderDeleteStatus;
        public java.util.List<StockDeltaRow> rows;
        /** 与 {@code result} 同值，供网关侧读 {@code outcome_code}（形状同上述契约）。 */
        public String outcomeCode;
    }

    /**
     * 执行一次「逐单库存偏差复算」（动作 {@code reconcile_order_stock_delta} 的只读复算部分）。
     *
     * <p>本接口一行都不写：该动作要求的写入接口（带 {@code stock>=n AND lock_stock>=n} 守卫）尚未建成，
     * 所以注册表里该动作的 {@code status} 仍是 {@code needs_api}、{@code enabled} 仍是 {@code false}。
     * 本接口交付的是「偏差能否被稳定复算出来、并归因到具体订单」这一步。
     *
     * <p>也不套用订单粒度的 {@code ops_lock_execution_auth}：那是「执行一次修复」的授权锁，
     * 而本接口不执行任何写入；受控手段 = {@code /internal/**} 前缀校验 + {@code mall.ops.enabled}
     * 开关，与其他只读对账接口采用同一套受控模式。
     *
     * @param orderId 请求参数 {@code order_id}；{@code null}/&lt;1 ⇒ 409 {@code ORDER_ID_REQUIRED|ORDER_ID_INVALID}；
     *                订单不存在 ⇒ 404 {@code ORDER_NOT_FOUND}
     */
    StockDeltaOutcome inspectOrderStockDelta(Long orderId);

    /**
     * 执行一次「逐单库存偏差修复」（动作 {@code reconcile_order_stock_delta} 的写入部分）。
     *
     * <p>目标值不由请求体给定（与 {@link #reconcileStockLockLedger} 同一条硬性规则）：请求体里只有
     * {@code order_id}，写成多少由服务层在事务内按在途占用合计现算——判定规则与只读复算接口完全一致
     * （未付款且未软删才占锁）。偏差行的修复 = 把该 sku 的 {@code lock_stock} CAS 回在途合计
     * （{@code expectCurrent} = 本事务刚读到的现值），全单全有或全无：任一行 CAS 命中 0 行
     * ⇒ 整单 409 {@code CONCURRENT_STATE_CHANGE}，不允许只提交一半就返回。
     *
     * <p>范围定界：本接口只修锁定账方向（lock_stock → 在途合计）。真实库存的「补扣减」
     * （支付实扣未落到 {@code stock} 的场景，见待办中的 {@code stock>=n} 守卫）属于业务规则面，
     * 退款回补库存的规则不擅自假设，本接口不做；注册表 {@code status_reason} 中照实标注
     * 「真实库存补扣减未含」。
     *
     * <p>证据行 98/102 硬跳：复算接口已把它们标为 {@code protectedEvidenceRow=true}，本接口对它们零写入，
     * SQL WHERE 里还有第二道 {@code id NOT IN (98,102)} 兜底。
     *
     * @param orderId 请求体 {@code order_id}；{@code null}/&lt;1 ⇒ 409、订单不存在 ⇒ 404（与只读复算同形状）
     */
    StockDeltaRepairOutcome repairOrderStockDelta(Long orderId);

    /**
     * 执行一次「收货状态修复」（动作 {@code reconcile_receive_status} 的执行部分）。
     *
     * <p>语义与注册表 {@code lock_rule} 逐字一致：单行 CAS {@code SET status=3, confirm_status=1,
     * receive_time=NOW() WHERE id=? AND status=2 AND delete_status=0}；命中 0 行 = 并发已被处理或状态不符
     * ⇒ 409 {@code CONCURRENT_STATE_CHANGE}。幂等：订单已是收货完成态
     * （status=3 且 confirm_status=1 且 receive_time 非空）⇒ 返回 {@code ALREADY_CONSISTENT} 零写入。
     * 非「已发货」且未收货的状态（0/1/4/5…）⇒ 409 {@code ORDER_NOT_RECEIVABLE}（不猜测状态机）。
     *
     * <p>目标状态不由请求体给定（请求体只有 {@code order_id}）；受控 = {@code /internal/**} 前缀校验 +
     * {@code mall.ops.enabled} 开关。不依赖订单商品行，因此没有库存/商品行前置检查。
     *
     * @param orderId 请求体 {@code order_id}；{@code null}/&lt;1 ⇒ 409、订单不存在 ⇒ 404
     */
    ReceiveStatusOutcome repairReceiveStatus(Long orderId);

    /** 退款结果对账：以支付通道的查询结果为权威读数，CAS 回填本地退款状态。 */
    RefundStatusOutcome reconcileRefundStatus(Long applyId);

    /** 退款结果对账结果（形状同上述契约）。 */
    class RefundStatusOutcome {
        /** {@code RECONCILED}（通道答 TRUE，refund_status 0→1）/ {@code REFUND_FAILED_CONFIRMED}（通道答 FALSE，0→2）
         *  / {@code ALREADY_CONSISTENT}（已是 1）/ {@code UNKNOWN}（通道说不清则保持 0，不猜测）。 */
        public String result;
        public Long applyId;
        /** 修复前的 refund_status（0 未知 / 1 成功 / 2 明确失败）。 */
        public Integer refundStatusBefore;
        public Integer refundStatusAfter;
        /** 通道对这次查询的原始回答：TRUE / FALSE / null（说不清）。 */
        public String channelAnswer;
        /** 受访通道名（{@code local} = 本地桩通道，结果未经真实支付通道验证）。 */
        public String channel;
        public int updatedRows;
        public String outcomeCode;
    }

    /** 收货状态修复结果（形状同上述契约）。 */
    class ReceiveStatusOutcome {
        /** {@code RECONCILED}（CAS 真回写）/ {@code ALREADY_CONSISTENT}（已是收货完成态）。 */
        public String result;
        public Long orderId;
        /** 修复前的订单状态（0/1/2/3/…；ALREADY_CONSISTENT 时 = 3）。 */
        public Integer statusBefore;
        /** CAS 写入的 receive_time（ISO 字符串；ALREADY_CONSISTENT = 库里原值）。 */
        public String receiveTime;
        public int updatedRows;
        public String outcomeCode;
    }

    /** 逐单修复的一行结果（一行 = 一个 sku）。 */
    class StockDeltaRepairRow {
        public Long skuId;
        /** 事务内刚读到的 {@code lock_stock} 现值（CAS 的 {@code expectCurrent}）。 */
        public Integer lockStockBefore;
        /** 事务内现算的 Σ在途（CAS 目标值）。 */
        public Integer target;
        /** 本行 CAS 实际改动行数（0 = 该行本已一致，跳过）。 */
        public Integer updatedRows;
        /** 证据行（sku 98/102，受保护的历史脏数据）：恒为 true 且零写入。 */
        public boolean protectedEvidenceRow;
    }

    /** 逐单修复结果（形状同上述契约；{@code outcome_code} 供网关侧读取）。 */
    class StockDeltaRepairOutcome {
        /** {@code RECONCILED}（至少一行真回写）/ {@code ALREADY_CONSISTENT}（全单零偏差）/ {@code NO_STOCK_ROWS}。 */
        public String result;
        public Long orderId;
        public Integer orderStatus;
        public Integer orderDeleteStatus;
        public java.util.List<StockDeltaRepairRow> rows;
        /** 全单 CAS 改动行数合计。 */
        public int updatedRows;
        public String outcomeCode;
    }

    /**
     * 券额度守恒复算结果（动作 {@code reconcile_coupon_quota} 的补发/回收部分）。
     *
     * <p>修改前后的两组 {@code quotaTotal}（= {@code count + receive_count}）必须逐值相等——
     * 这一对数值就是注册表 {@code verifier} 中「额度守恒」校验的可读形态，
     * 不能只用 {@code result} 一个词说明结果。
     */
    class CouponQuotaOutcome {
        /** {@code RECONCILED}（本次真回写）/ {@code ALREADY_CONSISTENT}（0 行、非异常）。 */
        public String result;
        public Long couponId;
        public Integer countBefore;
        public Integer receiveBefore;
        /** 真源：这张券在 {@code sms_coupon_history} 里实际几条。 */
        public Integer historyRows;
        public Integer countAfter;
        public Integer receiveAfter;
        public Integer quotaTotalBefore;
        public Integer quotaTotalAfter;
        public Integer updatedRows;
        public String outcomeCode;
    }

    /**
     * 执行一次「券额度补发/回收」（动作 {@code reconcile_coupon_quota}）。
     *
     * <p>要修的是哪一种账：领取链路是「{@code count-1}、{@code receive_count+1}、落一条 history」三件事，
     * 而这三件事没有跨语句原子性保证（{@code decreaseCount} 成功、{@code insertHistoryIfQuotaLeft} 被 per_limit
     * 挡下 ⇒ 名额扣了但没领出去）。复算的真源只能是 history 的行数：拿账面 {@code receive_count} 去
     * 「复算」账面，任何偏差都恒等于 0，那样的对账接口是无效的。
     *
     * <p>方向：{@code drift = receive_count - historyRows}。大于 0 = 账面多记了领取、名额被白占 ⇒ 补发
     * （{@code count+drift}）；小于 0 = 有人绕过守卫领走了 ⇒ 回收（{@code count+drift} 自然变小）。
     * 两支合起来是「守恒」：两列同笔写、方向相反 ⇒ 总额不变。
     *
     * <p>回收不许把剩余名额打成负数（那等于凭空多出一个发券口子）：服务层预检 + SQL 里
     * {@code nextCount >= 0} 第二道防线，与 {@code rollbackCountsOnHistoryDelete} 用 {@code GREATEST}
     * 钳制下限的做法一致。
     *
     * <p>与 {@code reconcile_stock_lock_ledger} 采用同一套受控模式：目标是券模板行而不是订单，不套用订单粒度的
     * {@code ops_lock_execution_auth}；受控 = {@code /internal/**} 前缀校验 + {@code mall.ops.enabled}
     * 开关 + SQL 守卫。
     *
     * @param couponId 请求体 {@code coupon_id}；{@code null}/&lt;1 ⇒ 409；模板不存在 ⇒ 404 {@code COUPON_NOT_FOUND}
     */
    CouponQuotaOutcome reconcileCouponQuota(Long couponId);
}
