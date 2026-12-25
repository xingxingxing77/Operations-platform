package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.shared.SettlementErrorCode;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.admin.merchant.settlement.dto.StatementAggregate;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.model.OmsMerchantStatement;
import com.dev.mall.model.UmsMerchant;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * B-MT9-4 月结单生成与查询：按账本 create_time 归自然月汇总，只允许生成已结束月份；
 * 同商家同月按唯一键 upsert，重复生成金额一致。
 */
@Service
public class MerchantStatementService {

    private static final Pattern MONTH_PATTERN = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    @Autowired
    private MerchantSettlementDao settlementDao;
    @Autowired
    private UmsMerchantMapper merchantMapper;

    @Transactional
    public List<OmsMerchantStatement> generate(String month, Long merchantId) {
        return doGenerate(month, merchantId);
    }

    @Transactional
    public List<OmsMerchantStatement> generatePreviousMonth() {
        String current = normalizeMonth(settlementDao.selectDbMonth());
        YearMonth previous = YearMonth.parse(current).minusMonths(1);
        return doGenerate(previous.toString(), null);
    }

    private List<OmsMerchantStatement> doGenerate(String month, Long merchantId) {
        String normalized = normalizeMonth(month);
        String currentMonth = settlementDao.selectDbMonth();
        if (normalized.compareTo(currentMonth) >= 0) {
            throw new ApiException(SettlementErrorCode.STATEMENT_MONTH_NOT_CLOSED);
        }
        if (merchantId != null) {
            UmsMerchant merchant = merchantMapper.selectByPrimaryKey(merchantId);
            if (merchant == null) {
                throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
            }
        }
        YearMonth ym = YearMonth.parse(normalized);
        String start = ym.atDay(1) + " 00:00:00";
        String nextStart = ym.plusMonths(1).atDay(1) + " 00:00:00";
        Date now = settlementDao.selectDbNow();
        if (merchantId != null) {
            return List.of(generateForMerchant(merchantId, normalized, start, nextStart, now));
        }
        List<Long> merchants = settlementDao.selectStatementMerchants(start, nextStart);
        List<OmsMerchantStatement> results = new ArrayList<>();
        for (Long id : merchants) {
            results.add(generateForMerchant(id, normalized, start, nextStart, now));
        }
        return results;
    }

    private OmsMerchantStatement generateForMerchant(Long merchantId, String month, String start, String nextStart,
                                                     Date now) {
        StatementAggregate agg = settlementDao.aggregateStatement(merchantId, start, nextStart);
        BigDecimal openingAvailable = nvl(agg == null ? null : agg.getOpeningAvailable());
        BigDecimal openingFrozen = nvl(agg == null ? null : agg.getOpeningFrozen());
        BigDecimal monthAvailableChange = nvl(agg == null ? null : agg.getMonthAvailableChange());
        BigDecimal monthFrozenChange = nvl(agg == null ? null : agg.getMonthFrozenChange());
        BigDecimal settledGross = nvl(agg == null ? null : agg.getSettledGross());
        BigDecimal settledCommission = nvl(agg == null ? null : agg.getSettledCommission());
        BigDecimal settledServiceFee = nvl(agg == null ? null : agg.getSettledServiceFee());
        BigDecimal settledNet = nvl(agg == null ? null : agg.getSettledNet());
        BigDecimal refundReversalGross = nvl(agg == null ? null : agg.getRefundReversalGross());
        BigDecimal refundReversalCommission = nvl(agg == null ? null : agg.getRefundReversalCommission());
        BigDecimal refundReversalServiceFee = nvl(agg == null ? null : agg.getRefundReversalServiceFee());
        BigDecimal refundReversalNet = nvl(agg == null ? null : agg.getRefundReversalNet());
        BigDecimal withdrawalAmount = nvl(agg == null ? null : agg.getWithdrawalAmount());
        int withdrawalCount = agg == null || agg.getWithdrawalCount() == null
                ? 0 : Math.toIntExact(agg.getWithdrawalCount());

        OmsMerchantStatement row = new OmsMerchantStatement();
        row.setMerchantId(merchantId);
        row.setStatementMonth(month);
        row.setOpeningAvailable(openingAvailable);
        row.setOpeningFrozen(openingFrozen);
        row.setSettledGross(settledGross);
        row.setSettledCommission(settledCommission);
        row.setSettledServiceFee(settledServiceFee);
        row.setSettledNet(settledNet);
        row.setRefundReversalGross(refundReversalGross);
        row.setRefundReversalCommission(refundReversalCommission);
        row.setRefundReversalServiceFee(refundReversalServiceFee);
        row.setRefundReversalNet(refundReversalNet);
        row.setWithdrawalAmount(withdrawalAmount);
        row.setWithdrawalCount(withdrawalCount);
        row.setNetServiceCharge(settledCommission.add(settledServiceFee)
                .subtract(refundReversalCommission).subtract(refundReversalServiceFee));
        row.setClosingAvailable(openingAvailable.add(monthAvailableChange));
        row.setClosingFrozen(openingFrozen.add(monthFrozenChange));
        row.setGeneratedAt(now);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        settlementDao.upsertStatement(row);
        OmsMerchantStatement saved = settlementDao.selectStatementByMerchantMonth(merchantId, month);
        if (saved == null) {
            throw new IllegalStateException("月结单 upsert 后读不到 merchantId=" + merchantId + " month=" + month);
        }
        return saved;
    }

    public CommonPage<OmsMerchantStatement> list(Long merchantId, String month, Integer pageSize, Integer pageNum) {
        String normalizedMonth = normalizeFilterMonth(month);
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        return CommonPage.restPage(settlementDao.selectStatements(merchantId, normalizedMonth));
    }

    public OmsMerchantStatement detailForMerchant(Long merchantId, Long id) {
        if (id == null || merchantId == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        OmsMerchantStatement row = settlementDao.selectStatementById(id);
        if (row == null || !merchantId.equals(row.getMerchantId())) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        return row;
    }

    public OmsMerchantStatement detailForPlatform(Long id) {
        OmsMerchantStatement row = id == null ? null : settlementDao.selectStatementById(id);
        if (row == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        return row;
    }

    private static String normalizeFilterMonth(String month) {
        if (month == null || month.isBlank()) {
            return null;
        }
        return normalizeMonth(month.trim());
    }

    private static String normalizeMonth(String month) {
        if (month == null || !MONTH_PATTERN.matcher(month.trim()).matches()) {
            throw new ApiException(SettlementErrorCode.STATEMENT_MONTH_INVALID);
        }
        String normalized = month.trim();
        try {
            YearMonth.parse(normalized);
        } catch (DateTimeParseException e) {
            throw new ApiException(SettlementErrorCode.STATEMENT_MONTH_INVALID);
        }
        return normalized;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return (value == null ? ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }
}
