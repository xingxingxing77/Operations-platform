package com.dev.mall.dao;

import com.dev.mall.model.OmsMerchantBalance;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.OmsOrderReturnApply;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

/**
 * B-MT9 结算引擎的持久层（扫描候选、锁行、结算/冲减更新与配置游标）。
 *
 * <p>时间统一取数据库 {@code NOW()}（{@link #selectDbNow()}）后再写入同一事务的各行，避免应用与库时钟差在月初/月末错月。
 */
public interface MerchantSettlementDao {

    /** 可结算候选：status=3、merchant_id>0、legacy=0、尚无结算行、无处理中售后。 */
    List<Long> selectSettleCandidates(@Param("afterId") Long afterId, @Param("limit") int limit);

    /** 结算后退款冲减候选：已成功退款、已有结算行、尚无调整行。 */
    List<Long> selectReversalCandidates(@Param("afterId") Long afterId, @Param("limit") int limit);

    /** 锁子单后取该子单全部售后申请（复查/锁定用）。 */
    List<OmsOrderReturnApply> selectAppliesForUpdate(@Param("subOrderId") Long subOrderId);

    /** 已有结算行时加锁读取；无行返回 null。 */
    OmsMerchantSettlement selectSettlementForUpdate(@Param("subOrderId") Long subOrderId);

    /** 结算行已完成 POST_SETTLE 调整的累计商品基数。 */
    BigDecimal sumPostSettleReversedGoodsBase(@Param("settlementId") Long settlementId);

    int updateSettlementReversal(@Param("id") Long id,
                                 @Param("reversedGross") BigDecimal reversedGross,
                                 @Param("reversedCommission") BigDecimal reversedCommission,
                                 @Param("reversedServiceFee") BigDecimal reversedServiceFee,
                                 @Param("reversedNet") BigDecimal reversedNet,
                                 @Param("status") Integer status,
                                 @Param("updateTime") Date updateTime);

    OmsMerchantBalance selectBalanceForUpdate(@Param("merchantId") Long merchantId);

    int insertBalanceIfAbsent(@Param("merchantId") Long merchantId, @Param("now") Date now);

    int updateConfigFields(@Param("id") Long id,
                           @Param("defaultCommissionRate") BigDecimal defaultCommissionRate,
                           @Param("defaultServiceFeeRate") BigDecimal defaultServiceFeeRate,
                           @Param("minWithdrawalAmount") BigDecimal minWithdrawalAmount,
                           @Param("configured") Integer configured,
                           @Param("updatedBy") String updatedBy,
                           @Param("updateTime") Date updateTime);

    int updateCursors(@Param("id") Long id, @Param("settleCursor") Long settleCursor,
                      @Param("reversalCursor") Long reversalCursor);

    Date selectDbNow();
}
