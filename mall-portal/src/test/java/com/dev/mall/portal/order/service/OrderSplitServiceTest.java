package com.dev.mall.portal.order.service;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.util.MerchantAmountAllocator;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-MT4 纯函数判据：六项金额拆单守恒、尾差吸收顺序、券权重为 0 拒绝、运费分摊兜底、
 * 父单状态投影 55 行合法组合与守恒断言（去掉守恒断言时本类最后一条会变红）。
 */
class OrderSplitServiceTest {

    private static CartPromotionItem cart(long merchantId, long productId, int quantity) {
        CartPromotionItem item = new CartPromotionItem();
        item.setMerchantId(merchantId);
        item.setProductId(productId);
        item.setQuantity(quantity);
        return item;
    }

    private static OmsOrderItem orderItem(long productId, String price, int quantity,
                                          String promotionUnit, String integrationUnit) {
        OmsOrderItem item = new OmsOrderItem();
        item.setProductId(productId);
        item.setProductPrice(new BigDecimal(price));
        item.setProductQuantity(quantity);
        item.setPromotionAmount(new BigDecimal(promotionUnit));
        item.setIntegrationAmount(new BigDecimal(integrationUnit));
        item.setCouponAmount(BigDecimal.ZERO);
        return item;
    }

    @Test
    @DisplayName("T01 三店混购六项守恒（金额分摊规格 §6 演算：商品额/运费/促销/券/积分/实付逐分相等）")
    void threeStoreSplitConservesSixItems() {
        List<CartPromotionItem> cartItems = List.of(
                cart(101L, 1001L, 2), cart(102L, 1002L, 1), cart(103L, 1003L, 3));
        List<OmsOrderItem> orderItems = List.of(
                orderItem(1001L, "100.00", 2, "5.00", "2.00"),
                orderItem(1002L, "80.00", 1, "0.00", "1.00"),
                orderItem(1003L, "50.00", 3, "2.00", "0.00"));

        OrderSplitService.SplitPlan plan = OrderSplitService.planSplit(
                cartItems, orderItems, List.of(0, 1, 2), new BigDecimal("20.00"), new BigDecimal("10.00"));

        assertThat(plan.subOrders()).hasSize(3);
        OrderSplitService.SubOrderDraft a = plan.subOrders().get(0);
        OrderSplitService.SubOrderDraft b = plan.subOrders().get(1);
        OrderSplitService.SubOrderDraft c = plan.subOrders().get(2);
        assertSub(a, 101L, "200.00", "4.55", "10.00", "9.10", "4.00", "181.45");
        assertSub(b, 102L, "80.00", "1.93", "0.00", "3.86", "1.00", "77.07");
        assertSub(c, 103L, "150.00", "3.52", "6.00", "7.04", "0.00", "140.48");
        assertThat(a.discountAmount()).isEqualByComparingTo("0.00");
        assertThat(b.discountAmount()).isEqualByComparingTo("0.00");
        assertThat(c.discountAmount()).isEqualByComparingTo("0.00");
        // A 行券额 9.10 按数量 2 拆成单件 4.55；C 行 7.04/3 四舍五入到分 = 2.35（写回明细单件列）
        assertThat(plan.itemUnitCoupons().get(0)).isEqualByComparingTo("4.55");
        assertThat(plan.itemUnitCoupons().get(2)).isEqualByComparingTo("2.35");

        OrderSplitService.assertConservation(plan.subOrders(),
                new BigDecimal("430.00"), new BigDecimal("10.00"), new BigDecimal("16.00"),
                new BigDecimal("20.00"), new BigDecimal("5.00"));
    }

    private static void assertSub(OrderSplitService.SubOrderDraft actual, long merchantId,
                                  String total, String freight, String promotion, String coupon,
                                  String integration, String pay) {
        assertThat(actual.merchantId()).isEqualTo(merchantId);
        assertThat(actual.totalAmount()).isEqualByComparingTo(total);
        assertThat(actual.freightAmount()).isEqualByComparingTo(freight);
        assertThat(actual.promotionAmount()).isEqualByComparingTo(promotion);
        assertThat(actual.couponAmount()).isEqualByComparingTo(coupon);
        assertThat(actual.integrationAmount()).isEqualByComparingTo(integration);
        assertThat(actual.payAmount()).isEqualByComparingTo(pay);
    }

    @Test
    @DisplayName("T02 尾差正负吸收：按子单号升序固定吸收；子单余额按 sub_order_sn 且与其固定宽度后缀同序")
    void remainderAbsorbsInStableOrder() {
        // 正尾差：0.10 分给 3 个等权子单 → 各 0.03 合计 0.09，多 0.01 给单号最小的 SN-A
        Map<String, BigDecimal> positive = MerchantAmountAllocator.allocate(new BigDecimal("0.10"),
                List.of(new MerchantAmountAllocator.Target<>("SN-C", BigDecimal.ONE),
                        new MerchantAmountAllocator.Target<>("SN-A", BigDecimal.ONE),
                        new MerchantAmountAllocator.Target<>("SN-B", BigDecimal.ONE)),
                Comparator.naturalOrder());
        assertThat(positive.get("SN-A")).isEqualByComparingTo("0.04");
        assertThat(positive.get("SN-B")).isEqualByComparingTo("0.03");
        assertThat(positive.get("SN-C")).isEqualByComparingTo("0.03");

        // 负尾差：0.03 分给 2 个等权子单 → HALF_EVEN 各 0.02 合计 0.04，多 0.01 从单号最小的 SN-A 扣回
        Map<String, BigDecimal> negative = MerchantAmountAllocator.allocate(new BigDecimal("0.03"),
                List.of(new MerchantAmountAllocator.Target<>("SN-B", BigDecimal.ONE),
                        new MerchantAmountAllocator.Target<>("SN-A", BigDecimal.ONE)),
                Comparator.naturalOrder());
        assertThat(negative.get("SN-A")).isEqualByComparingTo("0.01");
        assertThat(negative.get("SN-B")).isEqualByComparingTo("0.02");

        // planSplit 的子单顺序固定按 merchantId 升序，与固定宽度 sub_order_sn 后缀同序：shop 2 在 shop 10 前
        List<CartPromotionItem> cartItems = List.of(cart(10L, 1L, 1), cart(2L, 2L, 1));
        List<OmsOrderItem> orderItems = List.of(
                orderItem(1L, "10.00", 1, "0.00", "0.00"),
                orderItem(2L, "10.00", 1, "0.00", "0.00"));
        OrderSplitService.SplitPlan plan = OrderSplitService.planSplit(
                cartItems, orderItems, List.of(0, 1), new BigDecimal("0.03"), BigDecimal.ZERO);
        assertThat(plan.subOrders().get(0).merchantId()).isEqualTo(2L);
        assertThat(plan.subOrders().get(0).couponAmount()).isEqualByComparingTo("0.01");
        assertThat(plan.subOrders().get(1).merchantId()).isEqualTo(10L);
        assertThat(plan.subOrders().get(1).couponAmount()).isEqualByComparingTo("0.02");
        assertThat(OrderSplitService.subOrderSn("SN-P", 2L)).isLessThan(OrderSplitService.subOrderSn("SN-P", 10L));
    }

    @Test
    @DisplayName("T03 券前权重合计为 0 且券额 > 0 ⇒ 拒绝（不能让券额凭空消失）")
    void zeroCouponWeightWithPositiveCouponIsRejected() {
        List<CartPromotionItem> cartItems = List.of(cart(101L, 1L, 1));
        List<OmsOrderItem> orderItems = List.of(orderItem(1L, "100.00", 1, "100.00", "0.00"));
        assertThatThrownBy(() -> OrderSplitService.planSplit(
                cartItems, orderItems, List.of(0), new BigDecimal("10.00"), BigDecimal.ZERO))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("权重");
        // 券额 0 时同输入放行（正向对照）
        OrderSplitService.SplitPlan plan = OrderSplitService.planSplit(
                cartItems, orderItems, List.of(0), BigDecimal.ZERO, BigDecimal.ZERO);
        assertThat(plan.subOrders()).hasSize(1);
        assertThat(plan.subOrders().get(0).couponAmount()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("T04 运费按商品实付权重；全 0 退化为商品额权重；仍全 0 全记首个子单")
    void freightFallsBackToTotalAmountThenFirstSubOrder() {
        // 商品实付全 0（促销=商品额）→ 按商品额 100/100 分摊运费 10 → 各 5
        List<CartPromotionItem> cartItems = List.of(cart(101L, 1L, 1), cart(102L, 2L, 1));
        List<OmsOrderItem> payZero = List.of(
                orderItem(1L, "100.00", 1, "100.00", "0.00"),
                orderItem(2L, "100.00", 1, "100.00", "0.00"));
        OrderSplitService.SplitPlan fallbackTotal = OrderSplitService.planSplit(
                cartItems, payZero, List.of(0, 1), BigDecimal.ZERO, new BigDecimal("10.00"));
        assertThat(fallbackTotal.subOrders().get(0).freightAmount()).isEqualByComparingTo("5.00");
        assertThat(fallbackTotal.subOrders().get(1).freightAmount()).isEqualByComparingTo("5.00");
        assertThat(fallbackTotal.subOrders().get(0).payAmount()).isEqualByComparingTo("5.00");

        // 商品额也全 0 → 运费 10 全部记给 merchantId 升序第一张子单
        List<OmsOrderItem> allZero = List.of(
                orderItem(1L, "0.00", 1, "0.00", "0.00"),
                orderItem(2L, "0.00", 1, "0.00", "0.00"));
        OrderSplitService.SplitPlan fallbackFirst = OrderSplitService.planSplit(
                cartItems, allZero, List.of(0, 1), BigDecimal.ZERO, new BigDecimal("10.00"));
        assertThat(fallbackFirst.subOrders().get(0).merchantId()).isEqualTo(101L);
        assertThat(fallbackFirst.subOrders().get(0).freightAmount()).isEqualByComparingTo("10.00");
        assertThat(fallbackFirst.subOrders().get(1).freightAmount()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("T05 deriveParentStatus 覆盖 1~3 张子单的 55 行合法组合；4/5 同类；空/非法值/非法组合拒绝")
    void parentStatusProjectionCoversAllLegalCombinations() {
        int[] values = {0, 1, 2, 3, 4};
        int combos = 0;
        for (int n = 1; n <= 3; n++) {
            int[] pick = new int[n];
            combos += checkCombos(n, 0, 0, pick, values);
        }
        assertThat(combos).as("1 张 5 + 2 张 15 + 3 张 35 = 55 行合法组合").isEqualTo(55);

        // 状态 5 与 4 同类：把任一 4 换成 5，结果不变
        assertThat(OrderSplitService.deriveParentStatusOf(List.of(4, 5))).isEqualTo(4);
        assertThat(OrderSplitService.deriveParentStatusOf(List.of(3, 5))).isEqualTo(3);
        assertThat(OrderSplitService.deriveParentStatusOf(List.of(2, 5))).isEqualTo(2);
        assertThat(OrderSplitService.deriveParentStatusOf(List.of(1, 5))).isEqualTo(1);
        assertThat(OrderSplitService.deriveParentStatusOf(List.of(0, 5))).isEqualTo(0);

        assertThatThrownBy(() -> OrderSplitService.deriveParentStatusOf(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OrderSplitService.deriveParentStatusOf(List.of(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OrderSplitService.deriveParentStatusOf(List.of(6)))
                .isInstanceOf(IllegalArgumentException.class);
        // 列表里放 null status 的 OmsSubOrder 也必须拒绝
        OmsSubOrder bad = new OmsSubOrder();
        assertThatThrownBy(() -> OrderSplitService.deriveParentStatus(List.of(bad)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static int checkCombos(int n, int pos, int minIndex, int[] pick, int[] values) {
        if (pos == n) {
            int expected = expectedParentStatus(pick);
            List<Integer> statuses = new ArrayList<>();
            for (int v : pick) {
                statuses.add(values[v]);
            }
            assertThat(OrderSplitService.deriveParentStatusOf(statuses))
                    .as("组合 %s", statuses).isEqualTo(expected);
            // 同时验证建模入口 List<OmsSubOrder> 形状
            List<OmsSubOrder> subs = new ArrayList<>();
            for (int status : statuses) {
                OmsSubOrder sub = new OmsSubOrder();
                sub.setStatus(status);
                subs.add(sub);
            }
            assertThat(OrderSplitService.deriveParentStatus(subs)).isEqualTo(expected);
            return 1;
        }
        int total = 0;
        for (int i = minIndex; i < values.length; i++) {
            pick[pos] = i;
            total += checkCombos(n, pos + 1, i, pick, values);
        }
        return total;
    }

    private static int expectedParentStatus(int[] pick) {
        boolean any0 = false;
        boolean any1 = false;
        boolean any2or3 = false;
        boolean any3 = false;
        boolean allClosed = true;
        boolean allDoneOrClosed = true;
        for (int idx : pick) {
            int s = idx == 4 ? 4 : idx;
            any0 |= s == 0;
            any1 |= s == 1;
            any2or3 |= s == 2 || s == 3;
            any3 |= s == 3;
            allClosed &= s == 4;
            allDoneOrClosed &= s == 3 || s == 4;
        }
        if (any0) return 0;
        if (allClosed) return 4;
        if (allDoneOrClosed && any3) return 3;
        if (any2or3) return 2;
        if (any1) return 1;
        throw new IllegalStateException("impossible");
    }

    @Test
    @DisplayName("T04b 零权重商户不承接尾差（不适用券的商家不得凭空得到 0.01 券额）；输入金额先按分位对齐")
    void zeroWeightSubDoesNotAbsorbTailCents() {
        // merchant 101 不参与券（权重 0、id 最小），102/103/104 等权参与；券 0.10 分 3 份 raw 0.03 rem +0.01
        List<CartPromotionItem> cartItems = List.of(
                cart(101L, 1L, 1), cart(102L, 2L, 1), cart(103L, 3L, 1), cart(104L, 4L, 1));
        List<OmsOrderItem> orderItems = List.of(
                orderItem(1L, "100.00", 1, "0.00", "0.00"),
                orderItem(2L, "100.00", 1, "0.00", "0.00"),
                orderItem(3L, "100.00", 1, "0.00", "0.00"),
                orderItem(4L, "100.00", 1, "0.00", "0.00"));
        OrderSplitService.SplitPlan plan = OrderSplitService.planSplit(
                cartItems, orderItems, List.of(1, 2, 3), new BigDecimal("0.10"), BigDecimal.ZERO);
        assertThat(plan.subOrders().get(0).merchantId()).isEqualTo(101L);
        assertThat(plan.subOrders().get(0).couponAmount()).as("零权重商户不得承接尾差").isEqualByComparingTo("0.00");
        assertThat(plan.subOrders().get(1).couponAmount()).as("首个正权重商户承接 +0.01").isEqualByComparingTo("0.04");
        assertThat(plan.subOrders().get(2).couponAmount()).isEqualByComparingTo("0.03");
        assertThat(plan.subOrders().get(3).couponAmount()).isEqualByComparingTo("0.03");
        assertThat(plan.itemUnitCoupons().get(0)).isEqualByComparingTo("0.00");

        // 输入单价高精度先按分位 HALF_EVEN 对齐（10.015 -> 10.02），子单/父单都基于分位值算
        OrderSplitService.SplitPlan rounded = OrderSplitService.planSplit(
                List.of(cart(201L, 9L, 1)),
                List.of(orderItem(9L, "10.015", 1, "0.00", "0.00")),
                List.of(), BigDecimal.ZERO, BigDecimal.ZERO);
        assertThat(rounded.subOrders().get(0).totalAmount()).isEqualByComparingTo("10.02");
    }

    @Test
    @DisplayName("T03b 单件券额超过单件实付（实付为负）必须拒绝，即使子单/父单合计仍非负")
    void negativeItemRealAmountIsRejected() {
        // merchant 101 可用券但商品只值 10；merchant 102 不参与券、值 100；券额 30 全落 101 ⇒ 单件实付 -20
        List<CartPromotionItem> cartItems = List.of(cart(101L, 1L, 1), cart(102L, 2L, 1));
        List<OmsOrderItem> orderItems = List.of(
                orderItem(1L, "10.00", 1, "0.00", "0.00"),
                orderItem(2L, "100.00", 1, "0.00", "0.00"));
        assertThatThrownBy(() -> OrderSplitService.planSplit(
                cartItems, orderItems, List.of(0), new BigDecimal("30.00"), BigDecimal.ZERO))
                .isInstanceOf(ApiException.class).hasMessageContaining("实付金额不能为负数");
    }

    @Test
    @DisplayName("T06 守恒断言：非法输入（六项任一不等/子单实付公式不符/负金额）必须抛错")
    void conservationAssertionRejectsMismatch() {
        OrderSplitService.SubOrderDraft draft = new OrderSplitService.SubOrderDraft(
                101L, new BigDecimal("100.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("100.00"), new BigDecimal("0.00"));
        // 对照：一致的六项放行
        OrderSplitService.assertConservation(List.of(draft), new BigDecimal("100.00"), BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        // 父单商品额 101 而子单 100：必须拒绝（去掉守恒断言这条测试会变红）
        assertThatThrownBy(() -> OrderSplitService.assertConservation(List.of(draft),
                new BigDecimal("101.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO))
                .isInstanceOf(ApiException.class).hasMessageContaining("守恒");
        // 子单实付公式不符
        OrderSplitService.SubOrderDraft badPay = new OrderSplitService.SubOrderDraft(
                101L, new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, new BigDecimal("99.00"), BigDecimal.ZERO);
        assertThatThrownBy(() -> OrderSplitService.assertConservation(List.of(badPay),
                new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO))
                .isInstanceOf(ApiException.class);
        // 负金额（券额大于商品额）
        OrderSplitService.SubOrderDraft negative = new OrderSplitService.SubOrderDraft(
                101L, new BigDecimal("10.00"), BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("20.00"),
                BigDecimal.ZERO, new BigDecimal("-10.00"), BigDecimal.ZERO);
        assertThatThrownBy(() -> OrderSplitService.assertConservation(List.of(negative),
                new BigDecimal("10.00"), BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("20.00"), BigDecimal.ZERO))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("T07 支付入账前校验子单实付合计=父单实付；不等拒绝且不推进子单")
    void paySubOrdersRejectsMismatchedParentPay() {
        OmsSubOrderMapper subMapper = org.mockito.Mockito.mock(OmsSubOrderMapper.class);
        OmsOrderMapper orderMapper = org.mockito.Mockito.mock(OmsOrderMapper.class);
        OrderSplitService service = new OrderSplitService();
        ReflectionTestUtils.setField(service, "subOrderMapper", subMapper);
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        OmsSubOrder sub = new OmsSubOrder();
        sub.setMerchantId(101L);
        sub.setPayAmount(new BigDecimal("100.00"));
        OmsOrder parent = new OmsOrder();
        parent.setId(1L);
        parent.setPayAmount(new BigDecimal("101.00"));
        org.mockito.Mockito.when(subMapper.selectByParentOrderId(1L)).thenReturn(List.of(sub));
        org.mockito.Mockito.when(orderMapper.selectByPrimaryKey(1L)).thenReturn(parent);
        assertThatThrownBy(() -> service.paySubOrders(1L))
                .isInstanceOf(ApiException.class).hasMessageContaining("不相等");
        org.mockito.Mockito.verify(subMapper, org.mockito.Mockito.never()).updatePaidByParent(1L);
    }
}
