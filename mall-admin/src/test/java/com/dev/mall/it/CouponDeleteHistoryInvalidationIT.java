package com.dev.mall.it;

import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.SmsCouponHistory;
import com.dev.mall.mapper.SmsCouponHistoryMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.service.SmsCouponService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批234 · P-41 写侧候选②的活体判据（真 MySQL + 真 {@link SmsCouponService#delete}）。
 *
 * <p>背景：后台删券是物理删除，会员名下 {@code sms_coupon_history} 留下悬空 {@code coupon_id}
 * （P-41 曾借此把结算页打成 HTTP 500；批227 已在读侧挡住）。本批把写侧一致性补上：
 * <b>删券时把该券「从未使用」的领取流水置为已失效</b>（{@code use_status=2}，schema 注释里的既有值）。
 *
 * <p>四格：① 未使用流水 → 2；② 已使用流水保持 1 不动（真实使用审计，连着 order_id/order_sn ——
 * 这是「只动 0 的行」这条语义的**阳性对照**）；③ 同库另一张活券的流水不受牵连（更新按 coupon_id 收窄）；④ 无流水的普通删券照旧。
 * 🔴 全程只碰 {@code IT-B234-} 前缀的夹具行，收尾按 coupon_id 精确清理；共享 dev 库零写入。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b234-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class CouponDeleteHistoryInvalidationIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b234-" + UUID.randomUUID();
    private static final String NAME_PREFIX = "IT-B234-";

    @Autowired
    private SmsCouponService couponService;
    @Autowired
    private SmsCouponMapper couponMapper;
    @Autowired
    private SmsCouponHistoryMapper historyMapper;

    /** 本类建过的券 id —— 收尾连它的流水一起清，⛔ 不许碰到夹具之外的任何行 */
    private final List<Long> fixtureCouponIds = new ArrayList<>();

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @AfterEach
    void cleanUp() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (Long id : fixtureCouponIds) {
                s.execute("DELETE FROM sms_coupon_history WHERE coupon_id = " + id);
            }
            s.execute("DELETE FROM sms_coupon WHERE name LIKE '" + NAME_PREFIX + "%'");
        }
        fixtureCouponIds.clear();
    }

    @Test
    @DisplayName("删券后未使用流水置为已失效(2)，券本体消失")
    void unusedClaimTicketIsInvalidatedWhenCouponDeleted() throws Exception {
        long couponId = insertCoupon(NAME_PREFIX + "未使用置失效");
        long historyId = insertHistory(couponId, 100001L, 0, null, null);

        couponService.delete(couponId);

        assertEquals(0, countCoupons(couponId), "前置：券本体必须真删了（物理删除），否则置失效的前提不成立");
        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT use_status FROM sms_coupon_history WHERE id = ?")) {
            ps.setLong(1, historyId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "流水行必须还在（置失效≠删流水，保留领取记录）");
                assertEquals(2, rs.getInt(1), "未使用流水必须被置为已失效(2)");
                assertFalse(rs.next());
            }
        }
    }

    @Test
    @DisplayName("已使用流水保持原样：审计字段一个不动")
    void usedRowKeepsAuditIntact() throws Exception {
        long couponId = insertCoupon(NAME_PREFIX + "已使用不动");
        long historyId = insertHistory(couponId, 100002L, 1, 5566001L, "IT-B234-ORDER-SN");

        couponService.delete(couponId);

        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT use_status, order_id, order_sn FROM sms_coupon_history WHERE id = ?")) {
            ps.setLong(1, historyId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "use_status=1 是真实使用事实，删券不许改写");
                assertEquals(5566001L, rs.getLong(2), "order_id 审计字段不许动");
                assertEquals("IT-B234-ORDER-SN", rs.getString(3), "order_sn 审计字段不许动");
                assertFalse(rs.next());
            }
        }
    }

    @Test
    @DisplayName("同库另一张活券的未使用流水不受牵连（更新按 coupon_id 收窄）")
    void otherLiveCouponUnaffected() throws Exception {
        long doomedId = insertCoupon(NAME_PREFIX + "要删的");
        long survivorId = insertCoupon(NAME_PREFIX + "留着的");
        long doomedHistory = insertHistory(doomedId, 100003L, 0, null, null);
        long survivorHistory = insertHistory(survivorId, 100004L, 0, null, null);

        couponService.delete(doomedId);

        assertEquals(2, historyStatus(doomedHistory), "被删券的未使用流水 → 2");
        assertEquals(0, historyStatus(survivorHistory), "活券的未使用流水必须还是 0（阳性对照：更新范围只到被删的券）");
        assertEquals(1, countCoupons(survivorId), "活券本体必须还在");
    }

    @Test
    @DisplayName("无流水的普通删券照旧返回 1（既有三连删行为不回退）")
    void deleteWithoutHistoryStillSucceeds() {
        long couponId = insertCoupon(NAME_PREFIX + "无流水");

        int deleted = couponService.delete(couponId);

        assertEquals(1, deleted, "普通删券的返回值不许被新逻辑改变");
    }

    // ---- 夹具与裸读（不走被测映射，避免「代码坏了」与「夹具坏了」互相顶罪） ----

    private long insertCoupon(String name) {
        SmsCoupon coupon = new SmsCoupon();
        coupon.setName(name);
        coupon.setUseType(0);
        coupon.setAmount(new BigDecimal("10.00"));
        coupon.setMinPoint(new BigDecimal("99.00"));
        coupon.setPublishCount(100);
        coupon.setCount(100);
        coupon.setStartTime(new Date());
        coupon.setEndTime(new Date(System.currentTimeMillis() + 86_400_000L));
        couponMapper.insertSelective(coupon);
        fixtureCouponIds.add(coupon.getId());
        return coupon.getId();
    }

    private long insertHistory(long couponId, long memberId, int useStatus, Long orderId, String orderSn) {
        SmsCouponHistory row = new SmsCouponHistory();
        row.setCouponId(couponId);
        row.setMemberId(memberId);
        row.setCouponCode("IT-B234-" + couponId + "-" + memberId);
        row.setMemberNickname("批234夹具");
        row.setGetType(1);
        row.setCreateTime(new Date());
        row.setUseStatus(useStatus);
        if (orderId != null) {
            row.setOrderId(orderId);
        }
        if (orderSn != null) {
            row.setOrderSn(orderSn);
        }
        historyMapper.insertSelective(row);
        return row.getId();
    }

    private int historyStatus(long historyId) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT use_status FROM sms_coupon_history WHERE id = ?")) {
            ps.setLong(1, historyId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "流水行必须存在");
                return rs.getInt(1);
            }
        }
    }

    private int countCoupons(long couponId) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM sms_coupon WHERE id = ?")) {
            ps.setLong(1, couponId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
