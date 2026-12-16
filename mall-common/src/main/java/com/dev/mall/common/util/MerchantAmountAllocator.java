package com.dev.mall.common.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按权重把一笔金额分摊到多个目标（B-MT4）：每个目标先按权重比例 HALF_EVEN 保留 2 位，
 * 尾差按调用方给的固定顺序逐个目标 ±0.01 吸收，直到分位刚好相等；禁止任何目标分摊成负数。
 *
 * <p>权重为负或总额为负都按参数错误拒绝；总额为 0 时直接返回全 0（即使权重合计为 0，
 * 「券额为 0」是合法场景）。非零金额而权重合计为 0 必须由调用方拒绝或退化权重，这里抛错。
 */
public final class MerchantAmountAllocator {

    private static final BigDecimal CENT = new BigDecimal("0.01");

    private MerchantAmountAllocator() {
    }

    /** 一个参与分摊的目标：key 用于回填结果，weight 是该目标的权重（>=0）。 */
    public record Target<K>(K key, BigDecimal weight) {
    }

    /**
     * 分摊金额。
     *
     * @param total  待分摊总额（非负）
     * @param targets 目标及权重；key 必须唯一
     * @param order  尾差吸收顺序（升序），与输入顺序无关
     * @return 按 order 顺序排列的 Map（key -> 分摊额，scale=2）
     */
    public static <K> Map<K, BigDecimal> allocate(BigDecimal total, List<Target<K>> targets, Comparator<K> order) {
        BigDecimal amount = total == null ? BigDecimal.ZERO : total;
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("待分摊金额不能为负数：" + amount);
        }
        if (targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException("分摊目标不能为空");
        }
        if (order == null) {
            throw new IllegalArgumentException("尾差吸收顺序不能为空");
        }
        List<Target<K>> ordered = new ArrayList<>(targets);
        for (Target<K> target : ordered) {
            if (target.weight() == null || target.weight().signum() < 0) {
                throw new IllegalArgumentException("分摊权重不能为负：" + target.key());
            }
        }
        ordered.sort(Comparator.comparing(Target::key, order));
        Map<K, BigDecimal> result = new LinkedHashMap<>();
        for (Target<K> target : ordered) {
            if (result.containsKey(target.key())) {
                throw new IllegalArgumentException("分摊目标 key 重复：" + target.key());
            }
            result.put(target.key(), BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN));
        }
        BigDecimal normalized = amount.setScale(2, RoundingMode.HALF_EVEN);
        if (normalized.signum() == 0) {
            return result;
        }
        BigDecimal sumWeight = BigDecimal.ZERO;
        for (Target<K> target : ordered) {
            sumWeight = sumWeight.add(target.weight());
        }
        if (sumWeight.signum() == 0) {
            throw new IllegalArgumentException("权重合计为 0，无法分摊非零金额：" + normalized);
        }
        BigDecimal distributed = BigDecimal.ZERO;
        for (Target<K> target : ordered) {
            BigDecimal raw = normalized.multiply(target.weight())
                    .divide(sumWeight, 2, RoundingMode.HALF_EVEN);
            result.put(target.key(), raw);
            distributed = distributed.add(raw);
        }
        BigDecimal remaining = normalized.subtract(distributed);
        BigDecimal step = remaining.signum() > 0 ? CENT : CENT.negate();
        int guard = 0;
        while (remaining.signum() != 0) {
            if (++guard > 100000) {
                throw new IllegalStateException("尾差吸收未收敛：" + remaining);
            }
            boolean changed = false;
            for (Target<K> target : ordered) {
                if (remaining.signum() == 0) {
                    break;
                }
                // 零权重目标不承接尾差：它不参与分摊（如不适用券的商家/商品），承接 0.01 会造出无明细支撑的优惠
                if (target.weight().signum() <= 0) {
                    continue;
                }
                BigDecimal next = result.get(target.key()).add(step);
                if (next.signum() < 0) {
                    continue;
                }
                result.put(target.key(), next);
                remaining = remaining.subtract(step);
                changed = true;
            }
            if (!changed) {
                throw new IllegalStateException("无法在不出现负金额的前提下吸收尾差：" + remaining);
            }
        }
        return result;
    }
}
