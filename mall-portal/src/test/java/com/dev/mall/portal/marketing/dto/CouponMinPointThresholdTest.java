package com.dev.mall.portal.marketing.dto;

import com.dev.mall.portal.marketing.service.impl.UmsMemberCouponServiceImpl;

import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.portal.marketing.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.marketing.dto.SmsCouponHistoryDetail;
import com.dev.mall.model.SmsCouponProductCategoryRelation;
import com.dev.mall.portal.member.service.UmsMemberService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 优惠券使用门槛（minPoint）的比较必须按 BigDecimal 精确比较，不许经 {@code intValue()} 截断小数。
 *
 * <p>老写法 {@code totalAmount.subtract(minPoint).intValue() >= 0} 里 {@code intValue()} 是向零截断：
 * {@code 0.50 − 1.00 = -0.50} 截成 {@code 0} ⇒ 判成够格。受影响的不只是「带小数的门槛」，
 * 而是任何门槛下方不足 1 元的整段区间——现网 6 张券门槛全是整数，一样中招（99.50 对 100.00 那组用例）。
 *
 * <p>纯逻辑单测：只 stub 两条 dao/service，不起容器。
 */
class CouponMinPointThresholdTest {

    private final UmsMemberService memberService = mock(UmsMemberService.class);
    private final SmsCouponHistoryDao couponHistoryDao = mock(SmsCouponHistoryDao.class);
    /**
     * {@code listCart} 里多了一步"折扣券折扣列探测"（守卫式读法）。
     * 这里 stub 成 0 = {@code discount} 列不存在（未迁移的表结构）——正是本类关心的形态：
     * 走纯门槛逻辑、探测读取直接返回，既不碰 {@code discount} 列、也不影响本类任何一条断言。
     */
    private final SmsCouponDiscountDao smsCouponDiscountDao = mock(SmsCouponDiscountDao.class);
    private final UmsMemberCouponServiceImpl service = new UmsMemberCouponServiceImpl();

    private List<SmsCouponHistoryDetail> listCart(List<CartPromotionItem> cart, Integer type, SmsCouponHistoryDetail... details) {
        ReflectionTestUtils.setField(service, "memberService", memberService);
        ReflectionTestUtils.setField(service, "couponHistoryDao", couponHistoryDao);
        ReflectionTestUtils.setField(service, "smsCouponDiscountDao", smsCouponDiscountDao);
        when(smsCouponDiscountDao.countDiscountColumn()).thenReturn(0);
        UmsMember member = new UmsMember();
        member.setId(12L);
        when(memberService.getCurrentMember()).thenReturn(member);
        when(couponHistoryDao.getDetailList(anyLong())).thenReturn(List.of(details));
        return service.listCart(cart, type);
    }

    /** 有效期给成未来 30 天：用例只关心门槛比较，别让有效期那一半掺和进来（也避开时区差异那类坑） */
    private SmsCouponHistoryDetail coupon(int useType, String minPoint) {
        SmsCoupon c = new SmsCoupon();
        c.setId(77L);
        c.setUseType(useType);
        c.setMinPoint(minPoint == null ? null : new BigDecimal(minPoint));
        c.setEndTime(new Date(System.currentTimeMillis() + 30L * 24 * 3600 * 1000));
        SmsCouponHistoryDetail detail = new SmsCouponHistoryDetail();
        detail.setCoupon(c);
        return detail;
    }

    private SmsCouponHistoryDetail categoryCoupon(int useType, String minPoint, long categoryId) {
        SmsCouponHistoryDetail detail = coupon(useType, minPoint);
        SmsCouponProductCategoryRelation rel = new SmsCouponProductCategoryRelation();
        rel.setProductCategoryId(categoryId);
        detail.setCategoryRelationList(List.of(rel));
        return detail;
    }

    private CartPromotionItem item(String price, int quantity, Long categoryId) {
        CartPromotionItem item = new CartPromotionItem();
        item.setId(1L);
        item.setProductId(26L);
        item.setProductCategoryId(categoryId);
        item.setPrice(new BigDecimal(price));
        item.setReduceAmount(BigDecimal.ZERO);
        item.setQuantity(quantity);
        return item;
    }

    private boolean enabled(SmsCouponHistoryDetail detail, List<CartPromotionItem> cart) {
        return listCart(cart, 1, detail).contains(detail);
    }

    @Test
    @DisplayName("P-30 判据①：0.50 的车对 1.00 的门槛不再算够格（老写法这里必判可用）")
    void halfYuanCartNoLongerClearsOneYuanThreshold() {
        SmsCouponHistoryDetail c = coupon(0, "1.00");
        List<CartPromotionItem> cart = List.of(item("0.50", 1, 3L));

        assertThat(enabled(c, cart)).as("截断把 -0.50 变成 0 ⇒ 判够格，这正是前端口径里「可用券」虚高的来源").isFalse();
        assertThat(listCart(cart, 2, c)).as("同一张券必须落到不可用那一堆，不许凭空消失").containsExactly(c);
    }

    @Test
    @DisplayName("P-30 判据②：门槛恰好等于总额算够格（>= 那侧不能被改成 >）")
    void exactlyAtThresholdIsEnabled() {
        assertThat(enabled(coupon(0, "1.00"), List.of(item("1.00", 1, 3L)))).isTrue();
    }

    @Test
    @DisplayName("P-30 判据③：差一分就是差一分")
    void oneCentShortIsDisabled() {
        assertThat(enabled(coupon(0, "1.00"), List.of(item("0.99", 1, 3L)))).isFalse();
    }

    @Test
    @DisplayName("P-30 判据④：整数门槛同样有这一整段误判面（99.50 对 100.00）—— 现网 6 张券门槛全是整数")
    void integerThresholdsHaveTheSameOneYuanWindow() {
        assertThat(enabled(coupon(0, "100.00"), List.of(item("99.50", 1, 3L)))).as("99.50×1=99.50 < 100 ⇒ 不可用；老写法 (99.50−100).intValue()=0 ⇒ 可用").isFalse();
        assertThat(enabled(coupon(0, "100.00"), List.of(item("50.00", 2, 3L)))).as("50.00×2=100.00 恰好等于门槛 ⇒ 可用（>= 那侧）").isTrue();
    }

    @Test
    @DisplayName("P-30 判据⑤：指定分类券——分类内 0.50 元是「有钱」，老那半句 totalAmount.intValue()>0 会把它判死")
    void categoryBranchTreatsSubYuanAmountAsMoney() {
        SmsCouponHistoryDetail c = categoryCoupon(1, "0.50", 3L);
        assertThat(enabled(c, List.of(item("0.50", 1, 3L)))).isTrue();
    }

    @Test
    @DisplayName("P-30 判据⑥：指定分类券——车里没有该分类的货（分类内 0 元）仍判不可用（这条老语义不许翻面）")
    void categoryBranchStillRejectsEmptyCategory() {
        SmsCouponHistoryDetail c = categoryCoupon(1, "0.00", 9L);
        assertThat(enabled(c, List.of(item("50.00", 1, 3L)))).isFalse();
    }

    @Test
    @DisplayName("P-30 判据⑦：门槛为 null 当「没设门槛」放行，且不再 NPE 把整页打成 500")
    void nullThresholdPassesInsteadOfBlowingUp() {
        SmsCouponHistoryDetail c = coupon(0, null);
        assertThat(enabled(c, List.of(item("0.01", 1, 3L)))).isTrue();
    }

    @Test
    @DisplayName("P-30 判据⑧：过期券仍不可用（改门槛那半句不许顺手把时间那半改松）")
    void expiredCouponStaysDisabled() {
        SmsCouponHistoryDetail c = coupon(0, "0.00");
        c.getCoupon().setEndTime(new Date(System.currentTimeMillis() - 1000));
        assertThat(enabled(c, List.of(item("100.00", 1, 3L)))).isFalse();
    }

    @Test
    @DisplayName("E段-批345：use_type=NULL（0/1/2 之外）⇒ 归不可用档，两个 tab 不许都消失")
    void nullUseTypeLandsInDisabledTab() {
        SmsCouponHistoryDetail c = coupon(0, "0.00");
        c.getCoupon().setUseType(null);
        List<CartPromotionItem> cart = List.of(item("100.00", 1, 3L));

        assertThat(enabled(c, cart)).as("NULL 不是可用档").isFalse();
        assertThat(listCart(cart, 2, c)).as("改前这张券两头都不收 ⇒ 凭空消失；现在必须出现在不可用档").containsExactly(c);
    }
}
