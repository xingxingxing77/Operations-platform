package com.dev.mall.mapper;

import com.dev.mall.model.OmsRefundSideEffectFailLog;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** B-MT5 退款副作用失败账 Mapper；SQL 见同名 XML。 */
public interface OmsRefundSideEffectFailLogMapper {

    /** 记录一次失败；同 (apply_id, effect_type) 重撞时累加 attempts 并把状态拉回待重试。 */
    int recordFailure(@Param("applyId") Long applyId, @Param("orderId") Long orderId,
                      @Param("subOrderId") Long subOrderId, @Param("effectType") String effectType,
                      @Param("lastError") String lastError);

    OmsRefundSideEffectFailLog selectByPrimaryKey(@Param("id") Long id);

    List<OmsRefundSideEffectFailLog> selectByApplyId(@Param("applyId") Long applyId);

    List<OmsRefundSideEffectFailLog> selectPending(@Param("status") Integer status, @Param("limit") int limit);

    /** 原子抢占一条待重试记录：仅 status=0→3 的那一次成功；并发重试只有一个进入副作用执行。 */
    int claimRetry(@Param("id") Long id);

    /** 抢占后的重试失败：status 3→0，累加 attempts 并记录最后错误。 */
    int releaseRetry(@Param("id") Long id, @Param("lastError") String lastError);

    /** 重试成功：仅把已抢占（status=3）的记录置 1 并写 replay_time。 */
    int markResolved(@Param("id") Long id);
}
