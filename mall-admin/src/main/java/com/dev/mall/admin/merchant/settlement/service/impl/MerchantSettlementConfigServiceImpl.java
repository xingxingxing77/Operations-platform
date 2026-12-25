package com.dev.mall.admin.merchant.settlement.service.impl;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.admin.merchant.settlement.dto.MerchantRateParam;
import com.dev.mall.admin.merchant.settlement.dto.MerchantRateView;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigParam;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigView;
import com.dev.mall.mapper.OmsMerchantRateLogMapper;
import com.dev.mall.mapper.OmsSettlementConfigMapper;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.model.OmsMerchantRateLog;
import com.dev.mall.model.OmsSettlementConfig;
import com.dev.mall.model.UmsMerchant;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementConfigService;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;
import java.util.List;

/**
 * 结算全局配置与商家费率覆盖。
 *
 * <p>配置行固定 id=1；首次读取/更新自动补默认行（configured=0，费率 0）。改全局默认时按“改完后所有覆盖商家的生效两费率”
 * 复核之和不超过 1，任一越界整次拒绝且不部分生效；每次成功修改落一条 {@code oms_merchant_rate_log}。
 */
@Service
public class MerchantSettlementConfigServiceImpl implements MerchantSettlementConfigService {

    private static final long CONFIG_ID = 1L;
    private static final BigDecimal ONE = new BigDecimal("1");
    private static final BigDecimal DEFAULT_MIN_WITHDRAWAL = new BigDecimal("1.00");
    private static final BigDecimal ZERO_RATE = new BigDecimal("0.0000");
    private static final MerchantErrorCode INVALID = MerchantErrorCode.SETTLEMENT_CONFIG_INVALID;
    private static final MerchantErrorCode NOT_FOUND = MerchantErrorCode.SETTLEMENT_NOT_FOUND;

    @Autowired
    private OmsSettlementConfigMapper configMapper;
    @Autowired
    private OmsMerchantRateLogMapper rateLogMapper;
    @Autowired
    private UmsMerchantMapper merchantMapper;
    @Autowired
    private MerchantSettlementDao settlementDao;

    @Override
    @Transactional
    public SettlementConfigView getConfig() {
        return toView(ensureConfig());
    }

    @Override
    @Transactional
    public SettlementConfigView updateConfig(SettlementConfigParam param) {
        if (param == null) {
            throw new ApiException(INVALID);
        }
        OmsSettlementConfig cfg = ensureConfig();
        BigDecimal newCommission = param.getDefaultCommissionRate() == null
                ? cfg.getDefaultCommissionRate() : requireRate(param.getDefaultCommissionRate());
        BigDecimal newServiceFee = param.getDefaultServiceFeeRate() == null
                ? cfg.getDefaultServiceFeeRate() : requireRate(param.getDefaultServiceFeeRate());
        BigDecimal newMin = param.getMinWithdrawalAmount() == null
                ? cfg.getMinWithdrawalAmount() : requireMoney(param.getMinWithdrawalAmount());
        if (newCommission.add(newServiceFee).compareTo(ONE) > 0) {
            throw new ApiException(INVALID);
        }
        // 改全局默认时复核全部设了覆盖的商家：任一商家生效两费率之和 > 1 则整次拒绝
        List<UmsMerchant> overrides = merchantMapper.selectRateOverrides();
        if (overrides != null) {
            for (UmsMerchant m : overrides) {
                BigDecimal effCommission = m.getCommissionRate() == null ? newCommission : m.getCommissionRate();
                BigDecimal effServiceFee = m.getServiceFeeRate() == null ? newServiceFee : m.getServiceFeeRate();
                if (effCommission.add(effServiceFee).compareTo(ONE) > 0) {
                    throw new ApiException(INVALID);
                }
            }
        }
        String operator = currentOperator();
        Date now = new Date();
        cfg.setDefaultCommissionRate(newCommission);
        cfg.setDefaultServiceFeeRate(newServiceFee);
        cfg.setMinWithdrawalAmount(newMin);
        cfg.setConfigured(1);
        cfg.setUpdatedBy(operator);
        cfg.setUpdateTime(now);
        // 只改配置字段，避免把扫描游标写回旧值
        settlementDao.updateConfigFields(CONFIG_ID, newCommission, newServiceFee, newMin, 1, operator, now);
        insertRateLog(0L, newCommission, newServiceFee, operator, param.getRemark(), now);
        return toView(configMapper.selectByPrimaryKey(CONFIG_ID));
    }

    @Override
    @Transactional
    public MerchantRateView getRate(Long merchantId) {
        UmsMerchant merchant = requireMerchant(merchantId);
        return toRateView(merchant, ensureConfig());
    }

    @Override
    @Transactional
    public MerchantRateView updateRate(Long merchantId, MerchantRateParam param) {
        UmsMerchant merchant = requireMerchant(merchantId);
        if (param == null) {
            return toRateView(merchant, ensureConfig());
        }
        boolean clearCommission = Boolean.TRUE.equals(param.getClearCommissionRate());
        boolean clearServiceFee = Boolean.TRUE.equals(param.getClearServiceFeeRate());
        if ((param.getCommissionRate() != null && clearCommission)
                || (param.getServiceFeeRate() != null && clearServiceFee)) {
            throw new ApiException(INVALID);
        }
        if (param.getCommissionRate() == null && !clearCommission
                && param.getServiceFeeRate() == null && !clearServiceFee) {
            return toRateView(merchant, ensureConfig());
        }
        OmsSettlementConfig cfg = ensureConfig();
        BigDecimal newCommission = merchant.getCommissionRate();
        BigDecimal newServiceFee = merchant.getServiceFeeRate();
        if (param.getCommissionRate() != null) {
            newCommission = requireRate(param.getCommissionRate());
        } else if (clearCommission) {
            newCommission = null;
        }
        if (param.getServiceFeeRate() != null) {
            newServiceFee = requireRate(param.getServiceFeeRate());
        } else if (clearServiceFee) {
            newServiceFee = null;
        }
        BigDecimal effCommission = newCommission == null ? cfg.getDefaultCommissionRate() : newCommission;
        BigDecimal effServiceFee = newServiceFee == null ? cfg.getDefaultServiceFeeRate() : newServiceFee;
        if (effCommission.add(effServiceFee).compareTo(ONE) > 0) {
            throw new ApiException(INVALID);
        }
        String operator = currentOperator();
        Date now = new Date();
        merchantMapper.updateSettlementRate(merchantId, newCommission, newServiceFee);
        insertRateLog(merchantId, effCommission, effServiceFee, operator, param.getRemark(), now);
        merchant.setCommissionRate(newCommission);
        merchant.setServiceFeeRate(newServiceFee);
        return toRateView(merchant, cfg);
    }

    @Override
    public CommonPage<OmsMerchantRateLog> listRateHistory(Long merchantId, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        List<OmsMerchantRateLog> rows = rateLogMapper.selectList(merchantId);
        return CommonPage.restPage(rows);
    }

    private OmsSettlementConfig ensureConfig() {
        OmsSettlementConfig cfg = configMapper.selectByPrimaryKey(CONFIG_ID);
        if (cfg != null) {
            return cfg;
        }
        OmsSettlementConfig row = new OmsSettlementConfig();
        row.setId(CONFIG_ID);
        row.setDefaultCommissionRate(ZERO_RATE);
        row.setDefaultServiceFeeRate(ZERO_RATE);
        row.setMinWithdrawalAmount(DEFAULT_MIN_WITHDRAWAL);
        row.setConfigured(0);
        row.setSettleCursor(0L);
        row.setReversalCursor(0L);
        Date now = new Date();
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            configMapper.insert(row);
        } catch (DuplicateKeyException ignored) {
            // 并发首次读取：另一请求已建行，回读既有行
        }
        return configMapper.selectByPrimaryKey(CONFIG_ID);
    }

    private UmsMerchant requireMerchant(Long merchantId) {
        if (merchantId == null) {
            throw new ApiException(NOT_FOUND);
        }
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(merchantId);
        if (merchant == null) {
            throw new ApiException(NOT_FOUND);
        }
        return merchant;
    }

    private static BigDecimal requireRate(BigDecimal raw) {
        if (raw == null || raw.compareTo(BigDecimal.ZERO) < 0 || raw.compareTo(ONE) > 0
                || raw.stripTrailingZeros().scale() > 4) {
            throw new ApiException(INVALID);
        }
        return raw.setScale(4, RoundingMode.HALF_UP);
    }

    private static BigDecimal requireMoney(BigDecimal raw) {
        if (raw == null || raw.compareTo(BigDecimal.ZERO) < 0 || raw.stripTrailingZeros().scale() > 2) {
            throw new ApiException(INVALID);
        }
        return raw.setScale(2, RoundingMode.HALF_UP);
    }

    private void insertRateLog(Long merchantId, BigDecimal commissionRate, BigDecimal serviceFeeRate,
                               String operator, String remark, Date now) {
        OmsMerchantRateLog log = new OmsMerchantRateLog();
        log.setMerchantId(merchantId);
        log.setCommissionRate(commissionRate);
        log.setServiceFeeRate(serviceFeeRate);
        log.setOperator(operator);
        log.setRemark(remark);
        log.setCreateTime(now);
        rateLogMapper.insert(log);
    }

    private static SettlementConfigView toView(OmsSettlementConfig cfg) {
        SettlementConfigView view = new SettlementConfigView();
        view.setDefaultCommissionRate(cfg.getDefaultCommissionRate());
        view.setDefaultServiceFeeRate(cfg.getDefaultServiceFeeRate());
        view.setMinWithdrawalAmount(cfg.getMinWithdrawalAmount());
        view.setConfigured(cfg.getConfigured());
        view.setUpdatedBy(cfg.getUpdatedBy());
        view.setUpdateTime(cfg.getUpdateTime());
        return view;
    }

    private static MerchantRateView toRateView(UmsMerchant merchant, OmsSettlementConfig cfg) {
        MerchantRateView view = new MerchantRateView();
        view.setMerchantId(merchant.getId());
        view.setCommissionRate(merchant.getCommissionRate());
        view.setServiceFeeRate(merchant.getServiceFeeRate());
        view.setDefaultCommissionRate(cfg.getDefaultCommissionRate());
        view.setDefaultServiceFeeRate(cfg.getDefaultServiceFeeRate());
        view.setEffectiveCommissionRate(merchant.getCommissionRate() == null
                ? cfg.getDefaultCommissionRate() : merchant.getCommissionRate());
        view.setEffectiveServiceFeeRate(merchant.getServiceFeeRate() == null
                ? cfg.getDefaultServiceFeeRate() : merchant.getServiceFeeRate());
        return view;
    }

    /** 操作人取平台会话里的管理员用户名；无会话信息时退回登录 id。 */
    private static String currentOperator() {
        try {
            Object info = StpUtil.getSession().get(AuthConstant.STP_ADMIN_INFO);
            if (info instanceof UserDto user && user.getUsername() != null && !user.getUsername().isBlank()) {
                return user.getUsername();
            }
        } catch (RuntimeException ignored) {
            // 会话不可用时退回登录 id
        }
        try {
            return "admin:" + StpUtil.getLoginIdAsString();
        } catch (RuntimeException e) {
            return "admin:unknown";
        }
    }
}
