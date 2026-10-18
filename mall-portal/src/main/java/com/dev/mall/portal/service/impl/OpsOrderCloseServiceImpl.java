package com.dev.mall.portal.service.impl;

import com.dev.mall.portal.dao.OpsOrderCloseDao;
import com.dev.mall.portal.service.OpsOrderCloseService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * G-1（MO-M12a）收口写口的实现：**一次条件写 + 三分支分流**，零副作用外溢。
 *
 * <pre>
 * expect_status ∉ {1,2} ⇒ 409 PRECONDITION_FAILED（EXPECT_STATUS_OUT_OF_SCOPE）
 * CAS 1 行           ⇒ 200 CLOSED
 * CAS 0 行 + 已是 4  ⇒ 200 IDEMPOTENT_SKIP（changed=false）
 * CAS 0 行 + 查无单  ⇒ 404 ORDER_NOT_FOUND
 * CAS 0 行 + 其它态  ⇒ 409 CONCURRENT_STATE_CHANGE（ORDER_NOT_EXPECTED_STATUS）
 * </pre>
 *
 * <p>🔴 「已完成（3）」⛔ 不在可收口范围：已完成的单要取消得走售后，不在 S5 语义内 ⇒ 由 expect_status 白名单挡住。
 */
@Service
public class OpsOrderCloseServiceImpl implements OpsOrderCloseService {

    /** 可收口的来源态：1 待发货 / 2 已发货（已支付但未完成）。 */
    private static final List<Integer> CLOSABLE_FROM = List.of(1, 2);

    private static final int STATUS_CLOSED = 4;

    @Autowired
    private OpsOrderCloseDao opsOrderCloseDao;

    @Override
    @Transactional
    public Outcome close(OrderCloseRequest request) {
        Long orderId = request == null ? null : request.getOrderId();
        Integer expectStatus = request == null ? null : request.getExpectStatus();
        if (orderId == null || orderId <= 0) {
            throw new Rejected(409, "PRECONDITION_FAILED", "order_id 缺失或非法",
                    List.of("ORDER_ID_MISSING"));
        }
        if (expectStatus == null || !CLOSABLE_FROM.contains(expectStatus)) {
            // 目标态白名单：只允许从「待发货/已发货」收口。已完成(3)/待付款(0)/已关闭(4) 一律拒。
            throw new Rejected(409, "PRECONDITION_FAILED", "expect_status 只接受 1（待发货）或 2（已发货）",
                    List.of("EXPECT_STATUS_OUT_OF_SCOPE"));
        }
        int changed = opsOrderCloseDao.closePaidOrder(orderId, expectStatus);
        if (changed == 1) {
            return new Outcome("CLOSED", orderId, STATUS_CLOSED, true);
        }
        Integer current = opsOrderCloseDao.selectStatus(orderId);
        if (current == null) {
            throw new Rejected(404, "ORDER_NOT_FOUND", "订单不存在或已删除", List.of("ORDER_MISSING"));
        }
        if (current == STATUS_CLOSED) {
            return new Outcome("IDEMPOTENT_SKIP", orderId, current, false);
        }
        throw new Rejected(409, "CONCURRENT_STATE_CHANGE",
                "订单当前状态与 expect_status 不一致（可能被并发改成 " + current + "）",
                List.of("ORDER_NOT_EXPECTED_STATUS"));
    }

    /** 受控拒绝（与 `OpsReconcileServiceImpl.Rejected` 同形：带 HTTP 码 + 契约 code + 失败清单）。 */
    public static class Rejected extends RuntimeException {
        public final int httpStatus;
        public final String code;
        public final List<String> failed;

        public Rejected(int httpStatus, String code, String message, List<String> failed) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
            this.failed = failed == null ? new ArrayList<>() : new ArrayList<>(failed);
        }
    }
}
