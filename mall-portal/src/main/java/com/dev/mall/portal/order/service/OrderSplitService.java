package com.dev.mall.portal.order.service;

import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.util.MerchantAmountAllocator;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 下单拆单与子单履约核心（B-MT4）：
 * <ul>
 *   <li>纯函数：按商家把父单拆成子单、六项金额逐分守恒、父单状态投影（{@code deriveParentStatus}）；</li>
 *   <li>写库：父单插入后落子单、明细回填 {@code sub_order_id}、支付/取消/确认后的父子状态联动。</li>
 * </ul>
 *
 * <p>子单金额规则见 {@code 方案/商家维度与多租户/specs/金额分摊规格.md} §2~§3：
 * 平台券按子单券前商品实付权重分摊、尾差按子单号升序吸收；运费按子单商品实付权重、全 0 退化商品额、
 * 仍全 0 记首个子单。本级尾差顺序与子单号固定 19 位零填充后缀同序（即 merchantId 升序）。
 */
@Service
public class OrderSplitService {

    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    @Autowired
    private OmsOrderMapper orderMapper;

    /** 一张子单的分摊结果草稿（写库前）。 */
    public record SubOrderDraft(Long merchantId, BigDecimal totalAmount, BigDecimal freightAmount,
                                BigDecimal promotionAmount, BigDecimal couponAmount,
                                BigDecimal integrationAmount, BigDecimal payAmount, BigDecimal discountAmount) {
    }

    /** 拆单计划：子单草稿（按 merchantId 升序）+ 每个明细行写回的券单件额（与 orderItems 同下标）。 */
    public record SplitPlan(List<SubOrderDraft> subOrders, List<BigDecimal> itemUnitCoupons) {
    }

    /** 子单号 = 父单号 + "-" + 19 位零填充 merchantId，保证字符串升序与 merchantId 升序一致。 */
    public static String subOrderSn(String parentOrderSn, long merchantId) {
        return parentOrderSn + "-" + String.format("%019d", merchantId);
    }

    /**
     * 计算拆单计划并做守恒校验。
     *
     * @param cartItems        购物车行（与 orderItems 同序，提供 merchantId 归属快照）
     * @param orderItems       订单明细（已算好 promotion/integration 的单件金额）
     * @param eligibleIndices  参与平台券分摊的明细下标（空 = 不用券）
     * @param couponTarget     父单券优惠总额（>=0）
     * @param freightTarget    父单运费总额（第一版恒 0，算法按规格 §2.4 备而不用）
     */
    public static SplitPlan planSplit(List<CartPromotionItem> cartItems, List<OmsOrderItem> orderItems,
                                      List<Integer> eligibleIndices, BigDecimal couponTarget,
                                      BigDecimal freightTarget) {
        if (cartItems == null || orderItems == null || cartItems.isEmpty() || cartItems.size() != orderItems.size()) {
            throw new ApiException("购物车与明细必须非空且一一对应");
        }
        BigDecimal coupon = nonNegativeMoney(couponTarget, "券额");
        BigDecimal freight = nonNegativeMoney(freightTarget, "运费");
        Set<Integer> eligible = new HashSet<>(eligibleIndices == null ? List.of() : eligibleIndices);
        for (Integer idx : eligible) {
            if (idx == null || idx < 0 || idx >= orderItems.size()) {
                throw new ApiException("券分摊明细下标越界：" + idx);
            }
        }

        int n = orderItems.size();
        Map<Long, List<Integer>> indicesByMerchant = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            long merchantId = normalizeMerchantId(cartItems.get(i).getMerchantId());
            indicesByMerchant.computeIfAbsent(merchantId, key -> new ArrayList<>()).add(i);
        }

        // 1) 平台券：按子单券前商品实付权重分到子单，再按明细权重分到明细（尾差按固定升序吸收）
        List<BigDecimal> itemUnitCoupons = new ArrayList<>(java.util.Collections.nCopies(n, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN)));
        Map<Long, BigDecimal> subCoupon = new HashMap<>();
        for (Long merchantId : indicesByMerchant.keySet()) {
            subCoupon.put(merchantId, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN));
        }
        if (coupon.signum() > 0) {
            List<MerchantAmountAllocator.Target<Long>> subTargets = new ArrayList<>();
            BigDecimal totalWeight = BigDecimal.ZERO;
            for (Map.Entry<Long, List<Integer>> entry : indicesByMerchant.entrySet()) {
                BigDecimal weight = BigDecimal.ZERO;
                for (Integer idx : entry.getValue()) {
                    if (eligible.contains(idx)) {
                        weight = weight.add(couponWeight(orderItems.get(idx)));
                    }
                }
                totalWeight = totalWeight.add(weight);
                subTargets.add(new MerchantAmountAllocator.Target<>(entry.getKey(), weight));
            }
            if (totalWeight.signum() == 0) {
                throw new ApiException("优惠券分摊权重为 0，无法分摊非零券额：" + coupon);
            }
            Map<Long, BigDecimal> allocatedSub = MerchantAmountAllocator.allocate(coupon, subTargets, java.util.Comparator.naturalOrder());
            for (Map.Entry<Long, List<Integer>> entry : indicesByMerchant.entrySet()) {
                BigDecimal subAmount = allocatedSub.get(entry.getKey());
                subCoupon.put(entry.getKey(), subAmount);
                List<Integer> eligibleItems = new ArrayList<>();
                List<MerchantAmountAllocator.Target<Integer>> itemTargets = new ArrayList<>();
                for (Integer idx : entry.getValue()) {
                    if (eligible.contains(idx)) {
                        eligibleItems.add(idx);
                        itemTargets.add(new MerchantAmountAllocator.Target<>(idx, couponWeight(orderItems.get(idx))));
                    }
                }
                if (subAmount.signum() == 0 || eligibleItems.isEmpty()) {
                    continue;
                }
                Map<Integer, BigDecimal> allocatedItems = MerchantAmountAllocator.allocate(
                        subAmount, itemTargets, java.util.Comparator.naturalOrder());
                for (Integer idx : eligibleItems) {
                    OmsOrderItem item = orderItems.get(idx);
                    int quantity = quantityOf(item);
                    BigDecimal lineCoupon = allocatedItems.get(idx);
                    BigDecimal unit = lineCoupon.divide(BigDecimal.valueOf(quantity), 2, RoundingMode.HALF_EVEN);
                    // 单件券额不得把单件实付打成负数（规格 §2.1）；行合计 × 数量按分位四舍五入的尾差以子单分摊额为准
                    BigDecimal realUnit = money(item.getProductPrice())
                            .subtract(money(item.getPromotionAmount()))
                            .subtract(unit)
                            .subtract(money(item.getIntegrationAmount()));
                    if (realUnit.signum() < 0) {
                        throw new ApiException("明细实付金额不能为负数：productId=" + item.getProductId()
                                + " real=" + realUnit);
                    }
                    itemUnitCoupons.set(idx, unit);
                }
            }
        }

        // 2) 先算子单商品额/促销/积分与券后不含运费实付，再按规格 §2.4 分摊运费
        Map<Long, BigDecimal> subTotal = new LinkedHashMap<>();
        Map<Long, BigDecimal> subPromotion = new LinkedHashMap<>();
        Map<Long, BigDecimal> subIntegration = new LinkedHashMap<>();
        Map<Long, BigDecimal> subPayBeforeFreight = new LinkedHashMap<>();
        BigDecimal parentTotal = BigDecimal.ZERO;
        BigDecimal parentPromotion = BigDecimal.ZERO;
        BigDecimal parentIntegration = BigDecimal.ZERO;
        for (Map.Entry<Long, List<Integer>> entry : indicesByMerchant.entrySet()) {
            BigDecimal total = BigDecimal.ZERO;
            BigDecimal promotion = BigDecimal.ZERO;
            BigDecimal integration = BigDecimal.ZERO;
            for (Integer idx : entry.getValue()) {
                OmsOrderItem item = orderItems.get(idx);
                int quantity = quantityOf(item);
                BigDecimal qty = BigDecimal.valueOf(quantity);
                total = total.add(money(item.getProductPrice()).multiply(qty));
                promotion = promotion.add(money(item.getPromotionAmount()).multiply(qty));
                integration = integration.add(money(item.getIntegrationAmount()).multiply(qty));
            }
            BigDecimal couponAmount = subCoupon.get(entry.getKey());
            BigDecimal payBeforeFreight = total.subtract(promotion).subtract(couponAmount).subtract(integration);
            subTotal.put(entry.getKey(), total);
            subPromotion.put(entry.getKey(), promotion);
            subIntegration.put(entry.getKey(), integration);
            subPayBeforeFreight.put(entry.getKey(), payBeforeFreight);
            parentTotal = parentTotal.add(total);
            parentPromotion = parentPromotion.add(promotion);
            parentIntegration = parentIntegration.add(integration);
        }

        Map<Long, BigDecimal> subFreight = new HashMap<>();
        for (Long merchantId : indicesByMerchant.keySet()) {
            subFreight.put(merchantId, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN));
        }
        if (freight.signum() > 0) {
            List<MerchantAmountAllocator.Target<Long>> targets = new ArrayList<>();
            BigDecimal sum = BigDecimal.ZERO;
            for (Long merchantId : indicesByMerchant.keySet()) {
                BigDecimal weight = subPayBeforeFreight.get(merchantId).max(BigDecimal.ZERO);
                targets.add(new MerchantAmountAllocator.Target<>(merchantId, weight));
                sum = sum.add(weight);
            }
            if (sum.signum() == 0) {
                targets = new ArrayList<>();
                sum = BigDecimal.ZERO;
                for (Long merchantId : indicesByMerchant.keySet()) {
                    BigDecimal weight = subTotal.get(merchantId).max(BigDecimal.ZERO);
                    targets.add(new MerchantAmountAllocator.Target<>(merchantId, weight));
                    sum = sum.add(weight);
                }
            }
            if (sum.signum() == 0) {
                Long first = indicesByMerchant.keySet().iterator().next();
                subFreight.put(first, freight);
            } else {
                subFreight.putAll(MerchantAmountAllocator.allocate(freight, targets, java.util.Comparator.naturalOrder()));
            }
        }

        List<SubOrderDraft> drafts = new ArrayList<>();
        for (Long merchantId : indicesByMerchant.keySet()) {
            BigDecimal total = subTotal.get(merchantId);
            BigDecimal promotion = subPromotion.get(merchantId);
            BigDecimal integration = subIntegration.get(merchantId);
            BigDecimal couponAmount = subCoupon.get(merchantId);
            BigDecimal freightAmount = subFreight.get(merchantId);
            BigDecimal pay = total.add(freightAmount).subtract(promotion).subtract(couponAmount).subtract(integration);
            drafts.add(new SubOrderDraft(merchantId, total, freightAmount, promotion, couponAmount,
                    integration, pay, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN)));
        }
        assertConservation(drafts, parentTotal, freight, parentPromotion, coupon, parentIntegration);
        return new SplitPlan(drafts, itemUnitCoupons);
    }

    private static BigDecimal couponWeight(OmsOrderItem item) {
        BigDecimal base = money(item.getProductPrice())
                .subtract(money(item.getPromotionAmount()))
                .subtract(money(item.getIntegrationAmount()));
        if (base.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return base.multiply(BigDecimal.valueOf(quantityOf(item)));
    }

    private static int quantityOf(OmsOrderItem item) {
        Integer quantity = item.getProductQuantity();
        if (quantity == null || quantity < 0) {
            throw new ApiException("明细购买数量非法：" + quantity);
        }
        return quantity;
    }

    private static BigDecimal nonNegativeMoney(BigDecimal value, String name) {
        BigDecimal amount = value == null ? BigDecimal.ZERO : value;
        if (amount.signum() < 0) {
            throw new ApiException(name + "不能为负数：" + amount);
        }
        return amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static BigDecimal amount(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 金额统一按分位 HALF_EVEN（规格 §3）：写入 decimal(10,2) 前就对齐，保证落库后六项守恒。 */
    private static BigDecimal money(BigDecimal value) {
        return amount(value).setScale(2, RoundingMode.HALF_EVEN);
    }

    /**
     * 六项守恒断言（金额分摊规格 §2.5）：子单六项之和与父单逐项相等、每张子单实付公式成立、金额非负、折扣恒 0。
     * 不做任何修数，不符即抛错让调用方整笔回滚。
     */
    public static void assertConservation(List<SubOrderDraft> subOrders,
                                          BigDecimal totalAmount, BigDecimal freightAmount,
                                          BigDecimal promotionAmount, BigDecimal couponAmount,
                                          BigDecimal integrationAmount) {
        if (subOrders == null || subOrders.isEmpty()) {
            throw new ApiException("子单金额守恒校验失败：子单集合为空");
        }
        BigDecimal parentTotal = amount(totalAmount);
        BigDecimal parentFreight = amount(freightAmount);
        BigDecimal parentPromotion = amount(promotionAmount);
        BigDecimal parentCoupon = amount(couponAmount);
        BigDecimal parentIntegration = amount(integrationAmount);
        BigDecimal parentPay = parentTotal.add(parentFreight).subtract(parentPromotion)
                .subtract(parentCoupon).subtract(parentIntegration);
        BigDecimal sumTotal = BigDecimal.ZERO;
        BigDecimal sumFreight = BigDecimal.ZERO;
        BigDecimal sumPromotion = BigDecimal.ZERO;
        BigDecimal sumCoupon = BigDecimal.ZERO;
        BigDecimal sumIntegration = BigDecimal.ZERO;
        BigDecimal sumPay = BigDecimal.ZERO;
        BigDecimal sumDiscount = BigDecimal.ZERO;
        for (SubOrderDraft sub : subOrders) {
            BigDecimal total = amount(sub.totalAmount());
            BigDecimal freight = amount(sub.freightAmount());
            BigDecimal promotion = amount(sub.promotionAmount());
            BigDecimal coupon = amount(sub.couponAmount());
            BigDecimal integration = amount(sub.integrationAmount());
            BigDecimal pay = amount(sub.payAmount());
            BigDecimal discount = amount(sub.discountAmount());
            if (total.signum() < 0 || freight.signum() < 0 || promotion.signum() < 0 || coupon.signum() < 0
                    || integration.signum() < 0 || pay.signum() < 0 || discount.signum() < 0) {
                throw new ApiException("子单金额守恒校验失败：存在负金额 merchantId=" + sub.merchantId());
            }
            BigDecimal expectedPay = total.add(freight).subtract(promotion).subtract(coupon).subtract(integration);
            if (pay.compareTo(expectedPay) != 0) {
                throw new ApiException("子单金额守恒校验失败：子单实付公式不符 merchantId=" + sub.merchantId()
                        + " 期望=" + expectedPay + " 实际=" + pay);
            }
            if (discount.signum() != 0) {
                throw new ApiException("子单金额守恒校验失败：discount_amount 必须为 0 merchantId=" + sub.merchantId());
            }
            sumTotal = sumTotal.add(total);
            sumFreight = sumFreight.add(freight);
            sumPromotion = sumPromotion.add(promotion);
            sumCoupon = sumCoupon.add(coupon);
            sumIntegration = sumIntegration.add(integration);
            sumPay = sumPay.add(pay);
            sumDiscount = sumDiscount.add(discount);
        }
        if (parentPay.signum() < 0) {
            throw new ApiException("子单金额守恒校验失败：父单实付为负数 " + parentPay);
        }
        if (sumTotal.compareTo(parentTotal) != 0 || sumFreight.compareTo(parentFreight) != 0
                || sumPromotion.compareTo(parentPromotion) != 0 || sumCoupon.compareTo(parentCoupon) != 0
                || sumIntegration.compareTo(parentIntegration) != 0 || sumPay.compareTo(parentPay) != 0
                || sumDiscount.signum() != 0) {
            throw new ApiException("子单金额守恒校验失败：六项之和与父单不相等 期望[total=" + parentTotal
                    + ",freight=" + parentFreight + ",promotion=" + parentPromotion + ",coupon=" + parentCoupon
                    + ",integration=" + parentIntegration + ",pay=" + parentPay + "] 实际[total=" + sumTotal
                    + ",freight=" + sumFreight + ",promotion=" + sumPromotion + ",coupon=" + sumCoupon
                    + ",integration=" + sumIntegration + ",pay=" + sumPay + "]");
        }
    }

    public static int deriveParentStatusOf(List<Integer> statuses) {
        return com.dev.mall.common.util.ParentOrderStatusProjector.derive(statuses);
    }

    public static int deriveParentStatus(List<OmsSubOrder> subs) {
        if (subs == null || subs.isEmpty()) {
            throw new IllegalArgumentException("子单集合为空，无法推导父单状态");
        }
        List<Integer> statuses = new ArrayList<>();
        for (OmsSubOrder sub : subs) {
            statuses.add(sub == null ? null : sub.getStatus());
        }
        return deriveParentStatusOf(statuses);
    }

    private static long normalizeMerchantId(Long merchantId) {
        return merchantId == null ? MerchantConstant.PLATFORM_MERCHANT_ID : merchantId;
    }

    /**
     * 落库子单并把明细的 {@code sub_order_id} 回填（父单已插入、拿到 id/orderSn 之后调用）。
     */
    public List<OmsSubOrder> createSubOrders(OmsOrder parent, SplitPlan plan, List<OmsOrderItem> orderItems,
                                             List<CartPromotionItem> cartItems, Date now) {
        if (parent == null || parent.getId() == null || parent.getOrderSn() == null) {
            throw new IllegalStateException("父单尚未落库，不能创建子单");
        }
        if (plan == null || plan.subOrders() == null || plan.subOrders().isEmpty()) {
            throw new IllegalStateException("拆单计划为空");
        }
        if (orderItems == null || cartItems == null || orderItems.size() != cartItems.size()) {
            throw new IllegalArgumentException("购物车与明细必须一一对应");
        }
        Map<Long, Long> merchantToSubId = new HashMap<>();
        List<OmsSubOrder> created = new ArrayList<>();
        for (SubOrderDraft draft : plan.subOrders()) {
            OmsSubOrder sub = new OmsSubOrder();
            sub.setParentOrderId(parent.getId());
            sub.setSubOrderSn(subOrderSn(parent.getOrderSn(), draft.merchantId()));
            sub.setMerchantId(draft.merchantId());
            sub.setStatus(0);
            sub.setTotalAmount(draft.totalAmount());
            sub.setPayAmount(draft.payAmount());
            sub.setFreightAmount(draft.freightAmount());
            sub.setPromotionAmount(draft.promotionAmount());
            sub.setCouponAmount(draft.couponAmount());
            sub.setIntegrationAmount(draft.integrationAmount());
            sub.setDiscountAmount(draft.discountAmount());
            sub.setRefundStatus(0);
            sub.setReceiverName(parent.getReceiverName());
            sub.setReceiverPhone(parent.getReceiverPhone());
            sub.setReceiverProvince(parent.getReceiverProvince());
            sub.setReceiverCity(parent.getReceiverCity());
            sub.setReceiverRegion(parent.getReceiverRegion());
            sub.setReceiverDetailAddress(parent.getReceiverDetailAddress());
            sub.setAutoConfirmDay(parent.getAutoConfirmDay());
            sub.setLegacy(0);
            sub.setCreateTime(now);
            sub.setUpdateTime(now);
            subOrderMapper.insert(sub);
            if (sub.getId() == null) {
                throw new IllegalStateException("子单插入未返回主键 merchantId=" + draft.merchantId());
            }
            created.add(sub);
            merchantToSubId.put(draft.merchantId(), sub.getId());
        }
        for (int i = 0; i < orderItems.size(); i++) {
            long merchantId = normalizeMerchantId(cartItems.get(i).getMerchantId());
            Long subOrderId = merchantToSubId.get(merchantId);
            if (subOrderId == null) {
                throw new IllegalStateException("明细找不到对应子单 merchantId=" + merchantId);
            }
            orderItems.get(i).setSubOrderId(subOrderId);
        }
        int projected = deriveParentStatus(created);
        if (!Integer.valueOf(projected).equals(parent.getStatus())) {
            throw new IllegalStateException("下单后父单状态与子单投影不一致：父单=" + parent.getStatus() + " 投影=" + projected);
        }
        return created;
    }

    /** 父单支付成功后：全部新子单 0→1，并校验投影为 1。legacy 订单无子单时为兼容空操作。 */
    public void paySubOrders(Long parentOrderId) {
        List<OmsSubOrder> before = subOrderMapper.selectByParentOrderId(parentOrderId);
        if (before == null || before.isEmpty()) {
            return;
        }
        // 规格 §4：支付入账前先校验子单实付合计 = 父单实付，均值不等拒绝并回滚，避免坏账继续扣库存
        OmsOrder parent = orderMapper.selectByPrimaryKey(parentOrderId);
        if (parent == null) {
            throw new ApiException("父单不存在：" + parentOrderId);
        }
        BigDecimal subPaySum = BigDecimal.ZERO;
        for (OmsSubOrder sub : before) {
            subPaySum = subPaySum.add(amount(sub.getPayAmount()));
        }
        if (subPaySum.compareTo(amount(parent.getPayAmount())) != 0) {
            throw new ApiException("子单实付合计与父单不相等：parentOrderId=" + parentOrderId
                    + " subs=" + subPaySum + " parent=" + parent.getPayAmount());
        }
        subOrderMapper.updatePaidByParent(parentOrderId);
        List<OmsSubOrder> after = subOrderMapper.selectByParentOrderId(parentOrderId);
        int projected = deriveParentStatus(after);
        if (projected != 1) {
            throw new IllegalStateException("支付后子单状态投影非法：期望父单 1，投影=" + projected);
        }
        applyParentStatus(parentOrderId, projected);
    }

    /** 支付前整父单取消：全部新子单 0→4，并校验投影为 4。legacy 订单无子单时为兼容空操作。 */
    public void closeUnpaidSubOrders(Long parentOrderId) {
        List<OmsSubOrder> before = subOrderMapper.selectByParentOrderId(parentOrderId);
        if (before == null || before.isEmpty()) {
            return;
        }
        subOrderMapper.updateCloseUnpaidByParent(parentOrderId);
        List<OmsSubOrder> after = subOrderMapper.selectByParentOrderId(parentOrderId);
        int projected = deriveParentStatus(after);
        if (projected != 4) {
            throw new IllegalStateException("取消后子单状态投影非法：期望父单 4，投影=" + projected);
        }
        applyParentStatus(parentOrderId, projected);
    }

    /**
     * 任一子单状态变化后重算父单状态并写回；无子单（legacy 订单）返回 null 且不改父单。
     * 非法组合由投影函数抛错，事务回滚。
     */
    public Integer recomputeParentStatus(Long parentOrderId) {
        List<OmsSubOrder> subs = subOrderMapper.selectByParentOrderId(parentOrderId);
        if (subs == null || subs.isEmpty()) {
            return null;
        }
        int projected = deriveParentStatus(subs);
        applyParentStatus(parentOrderId, projected);
        return projected;
    }

    private void applyParentStatus(Long parentOrderId, int status) {
        OmsOrder parent = orderMapper.selectByPrimaryKey(parentOrderId);
        if (parent == null) {
            throw new IllegalStateException("父单不存在：" + parentOrderId);
        }
        OmsOrder update = new OmsOrder();
        update.setId(parentOrderId);
        update.setStatus(status);
        // 状态投影规格 §2.2：父单 confirm_status 仅在投影为 3 已完成时置 1
        if (status == 3) {
            update.setConfirmStatus(1);
        }
        orderMapper.updateByPrimaryKeySelective(update);
    }
}
