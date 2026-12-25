package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.admin.merchant.settlement.dto.MerchantBalanceView;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigView;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.model.OmsMerchantBalance;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.UmsMerchant;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * B-MT9-3 商家余额视图与结算/流水查询（商家面只按上下文商家过滤；平台面可指定/全量）。
 *
 * <p>余额行不存在按 0 展示（不建行）；时间筛选字符串直接作为 SQL 条件（{@code yyyy-MM-dd HH:mm:ss}）。
 */
@Service
public class MerchantSettlementAccountService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    @Autowired
    private MerchantSettlementDao settlementDao;
    @Autowired
    private MerchantSettlementConfigService configService;
    @Autowired
    private UmsMerchantMapper merchantMapper;

    public MerchantBalanceView balance(Long merchantId, boolean requireMerchant) {
        UmsMerchant merchant = merchantId == null ? null : merchantMapper.selectByPrimaryKey(merchantId);
        if (requireMerchant && merchant == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        SettlementConfigView cfg = configService.getConfig();
        OmsMerchantBalance bal = merchantId == null ? null : settlementDao.selectBalance(merchantId);
        MerchantBalanceView view = new MerchantBalanceView();
        view.setMerchantId(merchantId);
        view.setAvailableAmount(bal == null ? ZERO : nvl(bal.getAvailableAmount()));
        view.setFrozenAmount(bal == null ? ZERO : nvl(bal.getFrozenAmount()));
        view.setTotalSettledAmount(bal == null ? ZERO : nvl(bal.getTotalSettledAmount()));
        view.setTotalReversedAmount(bal == null ? ZERO : nvl(bal.getTotalReversedAmount()));
        view.setTotalWithdrawnAmount(bal == null ? ZERO : nvl(bal.getTotalWithdrawnAmount()));
        BigDecimal overrideCommission = merchant == null ? null : merchant.getCommissionRate();
        BigDecimal overrideServiceFee = merchant == null ? null : merchant.getServiceFeeRate();
        view.setCommissionRate(overrideCommission);
        view.setServiceFeeRate(overrideServiceFee);
        view.setDefaultCommissionRate(cfg.getDefaultCommissionRate());
        view.setDefaultServiceFeeRate(cfg.getDefaultServiceFeeRate());
        view.setMinWithdrawalAmount(cfg.getMinWithdrawalAmount());
        view.setEffectiveCommissionRate(nvlRate(overrideCommission == null
                ? cfg.getDefaultCommissionRate() : overrideCommission));
        view.setEffectiveServiceFeeRate(nvlRate(overrideServiceFee == null
                ? cfg.getDefaultServiceFeeRate() : overrideServiceFee));
        return view;
    }

    public CommonPage<OmsMerchantBalanceLedger> ledger(Long merchantId, String entryType, String startTime,
                                                       String endTime, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        return CommonPage.restPage(settlementDao.selectLedger(merchantId, trim(entryType),
                trim(startTime), trim(endTime)));
    }

    public CommonPage<OmsMerchantSettlement> settlements(Long merchantId, Long subOrderId, String startTime,
                                                         String endTime, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        return CommonPage.restPage(settlementDao.selectSettlements(merchantId, subOrderId,
                trim(startTime), trim(endTime)));
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    private static BigDecimal nvlRate(BigDecimal rate) {
        return (rate == null ? new BigDecimal("0.0000") : rate).setScale(4, RoundingMode.HALF_UP);
    }
}
