package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 会员积分/成长值的原子自增接口。
 *
 * <p>此前的实现是「读现值 → Java 相加 → 覆盖写」：同一会员两笔入账并发
 * （两个订单同时支付，或支付与评价两条链路同时发生）会各自读到同一个旧值，
 * 后提交的一笔把先提交的整笔覆盖（丢失更新），积分/成长值被少记且无迹可查。
 *
 * <p>现改为 SQL 侧 {@code SET x = IFNULL(x,0) + ?}，由 MySQL 行锁串行化。
 * 通用纪律：这类算术与守卫要写进 SQL，不要留在 Java 的读-改-写之间。
 * 管理员直接设定绝对值的写入口不走这里。
 */
public interface UmsMemberDao {

    /**
     * 原子自增积分与成长值；传负数即为回退（撤销入账走同一入口，如 {@code reverseIntegrationAndGrowth}）。
     *
     * @return 受影响行数（0 = 会员不存在）
     */
    int addIntegrationAndGrowth(@Param("id") Long id,
                                @Param("integrationDelta") Integer integrationDelta,
                                @Param("growthDelta") Integer growthDelta);
}
