package com.dev.mall.portal.service.impl;

import com.dev.mall.model.PmsProductLadder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批336 判据② · 门户算价读侧的阶梯行下网（{@link OmsPromotionServiceImpl#pickLadder}）。
 *
 * <p>写侧守卫（admin 的 {@code assertLadderRowsUsable}）只能管住**今后**的提交，库里已经存在的
 * 占位行、被直接 SQL 改坏的行、{@code discount} 为 NULL 的行还得靠这一侧挡 —— 而它失效的两种方式
 * 都是钱：{@code discount=0} ⇒ 优惠额等于整件原价（白拿）；{@code discount=NULL} ⇒ 这里 NPE 成结算 500。
 * 所以判据不止断言"没命中坏行"，还要把<b>算出来的优惠额必须严格小于原价</b>这一条钉死（判据②c）。
 */
class LadderPickUsableRowTest {

    private static final BigDecimal PRICE = new BigDecimal("1999.00");

    private static PmsProductLadder ladder(int count, String discount) {
        PmsProductLadder row = new PmsProductLadder();
        row.setCount(count);
        row.setDiscount(discount == null ? null : new BigDecimal(discount));
        row.setPrice(BigDecimal.ZERO);
        return row;
    }

    @Test
    @DisplayName("判据②a：只有占位行（count=0/discount=0）时，买几件都不命中 ⇒ 走无优惠分支")
    void placeholderRowIsNeverPicked() {
        List<PmsProductLadder> onlyPlaceholder = Collections.singletonList(ladder(0, "0.00"));
        assertNull(OmsPromotionServiceImpl.pickLadder(1, onlyPlaceholder));
        assertNull(OmsPromotionServiceImpl.pickLadder(99, onlyPlaceholder));
        // 阳性对照：同一把数量档换成合法行（count=1、discount=0.70）就必须命中，
        // 否则上面两条 assertNull 可能只是"pickLadder 恒返回 null"的假绿
        assertEquals("0.70", OmsPromotionServiceImpl.pickLadder(1,
                Collections.singletonList(ladder(1, "0.70"))).getDiscount().toPlainString());
    }

    @Test
    @DisplayName("判据②b：NULL / 0 / 1 / 负数四种坏行都跳过；同列表里的合法行照常命中")
    void badRowsAreSkippedNotTheWholeList() {
        List<PmsProductLadder> rows = new ArrayList<>(Arrays.asList(
                ladder(5, null), ladder(4, "0.00"), ladder(9, "1.00"), ladder(-2, "0.50"), ladder(3, "0.70")));
        PmsProductLadder picked = OmsPromotionServiceImpl.pickLadder(9, rows);
        assertEquals(3, picked.getCount(), "坏行不该参与命中，合法的 3 件行才是答案");
        assertFalse(OmsPromotionServiceImpl.isUsableLadder(null));
    }

    @Test
    @DisplayName("判据②c：命中行算出来的优惠额必须**严格小于原价**且不为 0（资损口径）")
    void pickedRowNeverGivesAwayTheWholePrice() {
        for (int buy = 1; buy <= 20; buy++) {
            PmsProductLadder picked = OmsPromotionServiceImpl.pickLadder(buy,
                    Arrays.asList(ladder(0, "0.00"), ladder(3, "0.70"), ladder(5, "0.60")));
            if (picked == null) {
                continue;
            }
            BigDecimal reduce = PRICE.subtract(picked.getDiscount().multiply(PRICE));
            assertTrue(reduce.signum() > 0, "买 " + buy + " 件优惠额为 0，等于没给促销");
            assertTrue(reduce.compareTo(PRICE) < 0, "买 " + buy + " 件优惠额 = 原价 ⇒ 白拿");
        }
        // 变异对照：数量档按从大到小取（买满 5 件该命中 0.60 而不是 0.70）
        assertEquals("0.60", OmsPromotionServiceImpl.pickLadder(5,
                Arrays.asList(ladder(3, "0.70"), ladder(5, "0.60"))).getDiscount().toPlainString());
    }

    @Test
    @DisplayName("判据②d：命中行的 discount 为 NULL 时不再 NPE（改前这条是结算 500）")
    void nullDiscountRowNoLongerThrows() {
        assertThrowsNullPointerExceptionOnLegacyShape();
        assertNull(OmsPromotionServiceImpl.pickLadder(7, Collections.singletonList(ladder(7, null))));
    }

    /**
     * 阳性对照：证明「discount=NULL 会炸」这个前提是**真的**，不是编出来的缺陷故事
     * （{@code getLadderPromotionMessage} 里就是 {@code getDiscount().multiply(...)}）。
     */
    private static void assertThrowsNullPointerExceptionOnLegacyShape() {
        PmsProductLadder nullDiscount = ladder(7, null);
        assertThrows(NullPointerException.class,
                () -> nullDiscount.getDiscount().multiply(BigDecimal.TEN));
    }

    @Test
    @DisplayName("判据②e：空列表 / null 列表 ⇒ null（没阶梯配置就是没优惠，不许抛）")
    void emptyAndNullListsReturnNull() {
        assertNull(OmsPromotionServiceImpl.pickLadder(5, Collections.emptyList()));
        assertNull(OmsPromotionServiceImpl.pickLadder(5, null));
    }
}
