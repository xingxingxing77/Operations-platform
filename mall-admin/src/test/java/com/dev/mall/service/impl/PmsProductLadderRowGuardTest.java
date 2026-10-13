package com.dev.mall.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.model.PmsProductLadder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批336 判据① · 后台写侧的阶梯价行下限（{@link PmsProductServiceImpl#assertLadderRowsUsable}）。
 *
 * <p>要挡的不是"填错了不好看"，是<b>整件免单</b>：后台商品页新增/删空阶梯行时填进去的就是
 * {@code {count:0,discount:0,price:0}}，而门户算价的命中条件是「购买数量 >= 行的 count」——
 * {@code count=0} 对任何数量都成立 ⇒ 命中 {@code discount=0} ⇒ 优惠额 = 原价 − 0×原价 = 原价。
 * 读侧的下网见 portal 的 {@code LadderPickUsableRowTest}，两把刀同一个口径。
 *
 * <p>判据⑤（未提交不动）也在这里钉：null / 空列表按 T-42「只改不删」的既有口径放行，
 * 不许把「这次没带阶梯价」也拒掉。
 */
class PmsProductLadderRowGuardTest {

    private static PmsProductLadder row(int count, String discount) {
        PmsProductLadder ladder = new PmsProductLadder();
        ladder.setCount(count);
        ladder.setDiscount(discount == null ? null : new BigDecimal(discount));
        ladder.setPrice(BigDecimal.ZERO);
        return ladder;
    }

    @Test
    @DisplayName("判据①a：后台占位行（count=0,discount=0）必拒 —— 放过去就是白拿")
    void placeholderRowIsRejected() {
        ApiException e = assertThrows(ApiException.class,
                () -> PmsProductServiceImpl.assertLadderRowsUsable(Collections.singletonList(row(0, "0.00"))));
        assertTrue(e.getMessage().contains("满足数量"), "要说清是数量那一列，实得：" + e.getMessage());
    }

    @Test
    @DisplayName("判据①b：折扣 0（免单）、1（不打折）、>1、NULL 四种都拒；0.70/0.05 两种都过")
    void discountBoundsAreAnOpenInterval() {
        for (String bad : new String[]{"0.00", "0", "1", "1.00", "1.50", null}) {
            ApiException e = assertThrows(ApiException.class,
                    () -> PmsProductServiceImpl.assertLadderRowsUsable(Collections.singletonList(row(3, bad))),
                    "折扣 " + bad + " 应当被拒");
            assertTrue(e.getMessage().contains("折扣必须在 0 与 1 之间"), "实得：" + e.getMessage());
        }
        assertDoesNotThrow(() -> PmsProductServiceImpl.assertLadderRowsUsable(
                Arrays.asList(row(3, "0.70"), row(5, "0.05"))));
    }

    @Test
    @DisplayName("判据①c：数量列 NULL 或负数同样拒（列本身可空，DDL 没有下限）")
    void nullAndNegativeCountRejected() {
        PmsProductLadder nullCount = new PmsProductLadder();
        nullCount.setDiscount(new BigDecimal("0.70"));
        assertThrows(ApiException.class,
                () -> PmsProductServiceImpl.assertLadderRowsUsable(Collections.singletonList(nullCount)));
        assertThrows(ApiException.class,
                () -> PmsProductServiceImpl.assertLadderRowsUsable(Collections.singletonList(row(-1, "0.70"))));
    }

    @Test
    @DisplayName("判据①d：报的是第几行（多行提交里只有一行坏时，运营要能定位）")
    void messageNamesTheRowOrdinal() {
        List<PmsProductLadder> rows = new ArrayList<>(Arrays.asList(row(3, "0.70"), row(0, "0.00")));
        ApiException e = assertThrows(ApiException.class,
                () -> PmsProductServiceImpl.assertLadderRowsUsable(rows));
        assertTrue(e.getMessage().startsWith("阶梯价格第 2 行"), "实得：" + e.getMessage());
    }

    @Test
    @DisplayName("判据⑤：未提交（null）与清空（空列表）都不拒 —— T-42「只改不删」口径")
    void unsubmittedAndClearedListsPassThrough() {
        assertDoesNotThrow(() -> PmsProductServiceImpl.assertLadderRowsUsable(null));
        assertDoesNotThrow(() -> PmsProductServiceImpl.assertLadderRowsUsable(Collections.emptyList()));
    }
}
