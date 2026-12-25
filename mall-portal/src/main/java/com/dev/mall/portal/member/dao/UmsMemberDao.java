package com.dev.mall.portal.member.dao;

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

    /**
     * 落一行积分明细（P4-2b）：与余额更新同连接执行，紧随其後调用；
     * 写失败由调用方按旁路口径处理（WARN 留痕，不抛），不让明细问题打断积分主链。
     *
     * @param changeType  0 增 / 1 减（按积分增量的方向，数量恒为绝对值）
     * @param changeCount 积分变化数量（绝对值）
     * @param sourceType  来源枚举（{@link com.dev.mall.portal.shared.constant.IntegrationChangeSource}）
     * @return 受影响行数
     */
    int insertIntegrationChangeHistory(@Param("memberId") Long memberId,
                                       @Param("changeType") int changeType,
                                       @Param("changeCount") int changeCount,
                                       @Param("operateMan") String operateMan,
                                       @Param("operateNote") String operateNote,
                                       @Param("sourceType") int sourceType);
}
