package com.dev.mall.admin.merchant.settlement.dao;

import com.dev.mall.admin.merchant.settlement.dto.StatementAggregate;
import com.dev.mall.model.OmsMerchantBalance;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantInvoice;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.OmsMerchantStatement;
import com.dev.mall.model.OmsMerchantWithdrawal;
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

    /** 当前数据库月份（YYYY-MM），月结单判断“是否已结束月份”用同一时钟。 */
    String selectDbMonth();

    /** 非加锁读余额（查询视图用；无行返回 null）。 */
    OmsMerchantBalance selectBalance(@Param("merchantId") Long merchantId);

    /** 余额流水筛选分页（调用方 PageHelper 分页；merchantId 必填）。 */
    List<OmsMerchantBalanceLedger> selectLedger(@Param("merchantId") Long merchantId,
                                                @Param("entryType") String entryType,
                                                @Param("startTime") String startTime,
                                                @Param("endTime") String endTime);

    /** 子单结算记录筛选分页（merchantId 必填；subOrderId/时间可空）。 */
    List<OmsMerchantSettlement> selectSettlements(@Param("merchantId") Long merchantId,
                                                  @Param("subOrderId") Long subOrderId,
                                                  @Param("startTime") String startTime,
                                                  @Param("endTime") String endTime);

    OmsMerchantWithdrawal selectWithdrawalByRequestNo(@Param("merchantId") Long merchantId,
                                                      @Param("requestNo") String requestNo);

    OmsMerchantWithdrawal selectWithdrawalByRequestNoForUpdate(@Param("merchantId") Long merchantId,
                                                               @Param("requestNo") String requestNo);

    OmsMerchantWithdrawal selectWithdrawalForUpdate(@Param("id") Long id);

    List<OmsMerchantWithdrawal> selectWithdrawals(@Param("merchantId") Long merchantId,
                                                  @Param("status") Integer status,
                                                  @Param("startTime") String startTime,
                                                  @Param("endTime") String endTime);

    int cancelWithdrawalCas(@Param("id") Long id, @Param("merchantId") Long merchantId,
                            @Param("now") Date now);

    int reviewWithdrawalCas(@Param("id") Long id, @Param("fromStatus") Integer fromStatus,
                            @Param("toStatus") Integer toStatus, @Param("reviewBy") String reviewBy,
                            @Param("reviewTime") Date reviewTime, @Param("reviewRemark") String reviewRemark,
                            @Param("now") Date now);

    int markWithdrawalPaidCas(@Param("id") Long id, @Param("channel") String channel,
                              @Param("tradeNo") String tradeNo, @Param("voucher") String voucher,
                              @Param("payoutBy") String payoutBy, @Param("payoutTime") Date payoutTime,
                              @Param("now") Date now);

    int updateWithdrawalLastError(@Param("id") Long id, @Param("lastError") String lastError,
                                  @Param("now") Date now);

    /** 月结单区间聚合：期初余额（start 之前）与当月（[start, nextStart)）各类账本合计；一次查询。 */
    StatementAggregate aggregateStatement(@Param("merchantId") Long merchantId,
                                          @Param("start") String start,
                                          @Param("nextStart") String nextStart);

    /** 当月有流水或有期初余额的商家（P9-15 不指定商家时批量生成）。 */
    List<Long> selectStatementMerchants(@Param("start") String start,
                                        @Param("nextStart") String nextStart);

    OmsMerchantStatement selectStatementById(@Param("id") Long id);

    OmsMerchantStatement selectStatementForUpdateById(@Param("id") Long id, @Param("merchantId") Long merchantId);

    OmsMerchantStatement selectStatementByMerchantMonth(@Param("merchantId") Long merchantId,
                                                        @Param("statementMonth") String statementMonth);

    /** 按 (merchant_id, statement_month) 唯一键 upsert，重复生成结果一致。 */
    int upsertStatement(OmsMerchantStatement row);

    List<OmsMerchantStatement> selectStatements(@Param("merchantId") Long merchantId,
                                                @Param("statementMonth") String statementMonth);

    /** 同商家同月是否存在待开票/已开票申请（被拒绝后可重新申请）。 */
    long countActiveInvoices(@Param("merchantId") Long merchantId,
                             @Param("statementMonth") String statementMonth);

    List<OmsMerchantInvoice> selectInvoices(@Param("merchantId") Long merchantId,
                                            @Param("statementMonth") String statementMonth,
                                            @Param("status") Integer status);

    OmsMerchantInvoice selectInvoiceById(@Param("id") Long id);

    OmsMerchantInvoice selectInvoiceForUpdate(@Param("id") Long id);

    int insertInvoice(OmsMerchantInvoice row);

    int issueInvoiceCas(@Param("id") Long id, @Param("invoiceCode") String invoiceCode,
                        @Param("invoiceNumber") String invoiceNumber,
                        @Param("invoiceFileUrl") String invoiceFileUrl,
                        @Param("handleBy") String handleBy, @Param("handleTime") Date handleTime,
                        @Param("handleRemark") String handleRemark, @Param("now") Date now);

    int rejectInvoiceCas(@Param("id") Long id, @Param("handleBy") String handleBy,
                         @Param("handleTime") Date handleTime, @Param("handleRemark") String handleRemark,
                         @Param("now") Date now);
}
