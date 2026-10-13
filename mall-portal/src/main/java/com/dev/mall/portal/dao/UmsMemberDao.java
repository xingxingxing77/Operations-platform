package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 批345 · E 段复核（后端）：会员积分/成长值的**原子自增口**。
 *
 * <p>改前 {@code addIntegrationAndGrowth} 是"读现值 → Java 相加 → 覆盖写"：
 * 同一会员两笔入账（两个订单并发支付、或支付与评价两条链撞上）各自读到同一个旧值，
 * 后提交的那笔把先提交的**整笔覆盖**（blind write，丢失更新）⇒ 积分/成长值少记且无痕。
 *
 * <p>SQL 侧 {@code SET x = IFNULL(x,0) + ?} 由 MySQL 行锁串行化 —— 与批336 的 SKU 库存同一条纪律：
 * **守卫/算术进 SQL，别留在 Java 的读改写之间**。绝对值写口（管理员改积分）不走这里。
 */
public interface UmsMemberDao {

    /**
     * 原子自增（负数为回退，同一入口：{@code reverseIntegrationAndGrowth} 就传负数）。
     *
     * @return 受影响行数（0 = 会员不存在）
     */
    int addIntegrationAndGrowth(@Param("id") Long id,
                                @Param("integrationDelta") Integer integrationDelta,
                                @Param("growthDelta") Integer growthDelta);
}
