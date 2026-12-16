package com.dev.mall.common.util;

import java.util.List;

/**
 * 父单状态投影（B-MT4 / 状态投影规格 §3.1）：子单状态是真源，父单 status 由子单集合推导。
 *
 * <p>规则从上到下取第一条命中：存在 0 ⇒ 0；全部 ∈{4,5} ⇒ 4；全部 ∈{3,4,5} 且至少一个 3 ⇒ 3；
 * 存在 2 或 3 ⇒ 2；存在 1 ⇒ 1；其余（空集合/越界值/非法值）一律拒绝，不允许把非法组合落库。
 */
public final class ParentOrderStatusProjector {

    private ParentOrderStatusProjector() {
    }

    public static int derive(List<Integer> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            throw new IllegalArgumentException("子单状态集合不能为空：没有子单不能推导父单状态");
        }
        boolean anyZero = false;
        boolean anyOne = false;
        boolean anyTwoOrThree = false;
        boolean anyThree = false;
        boolean allClosed = true;
        boolean allDoneOrClosed = true;
        for (Integer status : statuses) {
            if (status == null || status < 0 || status > 5) {
                throw new IllegalArgumentException("非法子单状态：" + status);
            }
            anyZero |= status == 0;
            anyOne |= status == 1;
            anyTwoOrThree |= status == 2 || status == 3;
            anyThree |= status == 3;
            boolean closed = status == 4 || status == 5;
            boolean doneOrClosed = status == 3 || closed;
            allClosed &= closed;
            allDoneOrClosed &= doneOrClosed;
        }
        if (anyZero) {
            return 0;
        }
        if (allClosed) {
            return 4;
        }
        if (allDoneOrClosed && anyThree) {
            return 3;
        }
        if (anyTwoOrThree) {
            return 2;
        }
        if (anyOne) {
            return 1;
        }
        throw new IllegalArgumentException("非法子单状态组合：" + statuses);
    }
}
