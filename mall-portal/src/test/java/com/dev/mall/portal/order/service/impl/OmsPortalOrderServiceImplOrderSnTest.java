package com.dev.mall.portal.order.service.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 订单号拼装判据（2026-10-26 真机现证：不传 payType 时订单号出现字面量 "null"）。
 */
class OmsPortalOrderServiceImplOrderSnTest {

    @Test
    void nullSourceAndPayTypeDoNotLeakNullLiteral() {
        String sn = OmsPortalOrderServiceImpl.formatOrderSn("20261026", null, null, 5L);

        assertFalse(sn.contains("null"), "订单号不得含字面量 null：" + sn);
        assertEquals("202610260000000005", sn);
        assertEquals(18, sn.length(), "日期8+来源2+支付2+序号6");
    }

    @Test
    void providedTypesKeepTheirSegments() {
        assertEquals("202610260101000005", OmsPortalOrderServiceImpl.formatOrderSn("20261026", 1, 1, 5L));
    }

    @Test
    void incrementWiderThanSixDigitsIsAppendedAsIs() {
        String sn = OmsPortalOrderServiceImpl.formatOrderSn("20261026", 1, 0, 1234567L);

        assertEquals("2026102601001234567", sn);
    }
}
