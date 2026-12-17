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

    int markResolved(@Param("id") Long id);
}
