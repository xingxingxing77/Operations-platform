package com.dev.mall.admin.merchant.settlement.service;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.merchant.settlement.service.PayoutChannel;
import com.dev.mall.admin.merchant.settlement.service.PayoutContext;
import com.dev.mall.admin.shared.SettlementErrorCode;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigView;
import com.dev.mall.admin.merchant.settlement.dto.WithdrawalApplyParam;
import com.dev.mall.admin.merchant.settlement.dto.WithdrawalPayoutParam;
import com.dev.mall.admin.merchant.settlement.dto.WithdrawalReviewParam;
import com.dev.mall.mapper.OmsMerchantBalanceLedgerMapper;
import com.dev.mall.mapper.OmsMerchantBalanceMapper;
import com.dev.mall.mapper.OmsMerchantWithdrawalMapper;
import com.dev.mall.model.OmsMerchantBalance;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantWithdrawal;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;
import java.util.concurrent.ThreadLocalRandom;

/**
 * B-MT9-3 提现申请、审核与打款（余额冻结/解冻/扣减 + 账本）。
 *
 * <p>状态：0 待审核 → 1 审核通过待打款 → 2 已打款；0 → 3 已拒绝；0 → 4 已取消。
 * 状态流转走 CAS，余额行加锁后变动与账本同事务；申请按 {@code request_no} 幂等，打款按状态 2 幂等。
 * 打款只校验冻结余额足够，不校验可用余额（审核后可用被退款冲成负数仍照常打款）。
 */
@Service
public class MerchantWithdrawalService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final int STATUS_PENDING = 0;
    private static final int STATUS_APPROVED = 1;
    private static final int STATUS_PAID = 2;
    private static final int STATUS_REJECTED = 3;
    private static final int STATUS_CANCELLED = 4;

    @Autowired
    private MerchantSettlementDao settlementDao;
    @Autowired
    private OmsMerchantWithdrawalMapper withdrawalMapper;
    @Autowired
    private OmsMerchantBalanceMapper balanceMapper;
    @Autowired
    private OmsMerchantBalanceLedgerMapper ledgerMapper;
    @Autowired
    private MerchantSettlementConfigService configService;
    @Autowired
    private ObjectProvider<PayoutChannel> payoutChannelProvider;

    @Transactional
    public OmsMerchantWithdrawal apply(Long merchantId, WithdrawalApplyParam param) {
        if (param == null || param.getAmount() == null || param.getAmount().signum() <= 0
                || param.getAmount().stripTrailingZeros().scale() > 2) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_AMOUNT_INVALID);
        }
        BigDecimal amount = param.getAmount().setScale(2, RoundingMode.HALF_UP);
        String requestNo = trim(param.getRequestNo());
        if (requestNo != null && requestNo.length() > 64) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        SettlementConfigView cfg = configService.getConfig();
        BigDecimal min = cfg.getMinWithdrawalAmount() == null ? ZERO : cfg.getMinWithdrawalAmount();
        if (amount.compareTo(min) < 0) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_AMOUNT_INVALID);
        }
        // 先锁余额行串行化同一商家的申请，再在锁内查幂等请求号（锁定读能看到并发已提交记录）
        OmsMerchantBalance balance = settlementDao.selectBalanceForUpdate(merchantId);
        if (requestNo != null) {
            OmsMerchantWithdrawal existing = settlementDao.selectWithdrawalByRequestNoForUpdate(merchantId, requestNo);
            if (existing != null) {
                if (nvl(existing.getAmount()).compareTo(amount) == 0) {
                    return existing;
                }
                throw new ApiException(SettlementErrorCode.WITHDRAWAL_DUPLICATE_REQUEST);
            }
        }
        if (balance == null || nvl(balance.getAvailableAmount()).signum() <= 0
                || amount.compareTo(nvl(balance.getAvailableAmount())) > 0) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_AMOUNT_INVALID);
        }
        Date now = settlementDao.selectDbNow();
        String remark = cap(trim(param.getRemark()), 255);
        OmsMerchantWithdrawal row = null;
        for (int attempt = 0; attempt < 3 && row == null; attempt++) {
            OmsMerchantWithdrawal candidate = new OmsMerchantWithdrawal();
            candidate.setWithdrawalNo(newWithdrawalNo());
            candidate.setMerchantId(merchantId);
            candidate.setAmount(amount);
            candidate.setStatus(STATUS_PENDING);
            candidate.setRequestNo(requestNo);
            candidate.setApplyRemark(remark);
            candidate.setCreateTime(now);
            candidate.setUpdateTime(now);
            try {
                withdrawalMapper.insert(candidate);
                row = candidate;
            } catch (DuplicateKeyException e) {
                if (requestNo != null) {
                    OmsMerchantWithdrawal existing = settlementDao.selectWithdrawalByRequestNoForUpdate(merchantId, requestNo);
                    if (existing != null) {
                        if (nvl(existing.getAmount()).compareTo(amount) == 0) {
                            return existing;
                        }
                        throw new ApiException(SettlementErrorCode.WITHDRAWAL_DUPLICATE_REQUEST);
                    }
                }
            }
        }
        if (row == null) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_DUPLICATE_REQUEST);
        }
        BigDecimal availableAfter = nvl(balance.getAvailableAmount()).subtract(amount);
        BigDecimal frozenAfter = nvl(balance.getFrozenAmount()).add(amount);
        balance.setAvailableAmount(availableAfter);
        balance.setFrozenAmount(frozenAfter);
        balance.setUpdateTime(now);
        balanceMapper.updateByPrimaryKey(balance);
        insertLedger(merchantId, "WITHDRAW_APPLY", "WITHDRAW_APPLY:" + row.getId(), row.getId(),
                amount.negate(), amount, availableAfter, frozenAfter, remark, now);
        return withdrawalMapper.selectByPrimaryKey(row.getId());
    }

    @Transactional
    public OmsMerchantWithdrawal cancel(Long merchantId, Long id) {
        OmsMerchantWithdrawal withdrawal = requireOwned(merchantId, id);
        Date now = settlementDao.selectDbNow();
        if (settlementDao.cancelWithdrawalCas(id, merchantId, now) == 0) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        OmsMerchantBalance balance = settlementDao.selectBalanceForUpdate(merchantId);
        if (balance == null) {
            throw new IllegalStateException("提现取消时余额账户不存在 merchantId=" + merchantId);
        }
        BigDecimal amount = nvl(withdrawal.getAmount());
        BigDecimal availableAfter = nvl(balance.getAvailableAmount()).add(amount);
        BigDecimal frozenAfter = nvl(balance.getFrozenAmount()).subtract(amount);
        balance.setAvailableAmount(availableAfter);
        balance.setFrozenAmount(frozenAfter);
        balance.setUpdateTime(now);
        balanceMapper.updateByPrimaryKey(balance);
        insertLedger(merchantId, "WITHDRAW_CANCEL", "WITHDRAW_CANCEL:" + id, id,
                amount, amount.negate(), availableAfter, frozenAfter, "商家取消待审核提现", now);
        return withdrawalMapper.selectByPrimaryKey(id);
    }

    @Transactional
    public OmsMerchantWithdrawal approve(Long id, WithdrawalReviewParam param) {
        OmsMerchantWithdrawal withdrawal = requireExists(id);
        if (Integer.valueOf(STATUS_PAID).equals(withdrawal.getStatus())) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        Date now = settlementDao.selectDbNow();
        String remark = cap(param == null ? null : trim(param.getRemark()), 255);
        if (settlementDao.reviewWithdrawalCas(id, STATUS_PENDING, STATUS_APPROVED, currentOperator(),
                now, remark, now) == 0) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        return withdrawalMapper.selectByPrimaryKey(id);
    }

    @Transactional
    public OmsMerchantWithdrawal reject(Long id, WithdrawalReviewParam param) {
        OmsMerchantWithdrawal withdrawal = requireExists(id);
        Date now = settlementDao.selectDbNow();
        String remark = cap(param == null ? null : trim(param.getRemark()), 255);
        if (settlementDao.reviewWithdrawalCas(id, STATUS_PENDING, STATUS_REJECTED, currentOperator(),
                now, remark, now) == 0) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        OmsMerchantBalance balance = settlementDao.selectBalanceForUpdate(withdrawal.getMerchantId());
        if (balance == null) {
            throw new IllegalStateException("提现拒绝时余额账户不存在 merchantId=" + withdrawal.getMerchantId());
        }
        BigDecimal amount = nvl(withdrawal.getAmount());
        BigDecimal availableAfter = nvl(balance.getAvailableAmount()).add(amount);
        BigDecimal frozenAfter = nvl(balance.getFrozenAmount()).subtract(amount);
        balance.setAvailableAmount(availableAfter);
        balance.setFrozenAmount(frozenAfter);
        balance.setUpdateTime(now);
        balanceMapper.updateByPrimaryKey(balance);
        insertLedger(withdrawal.getMerchantId(), "WITHDRAW_REJECT", "WITHDRAW_REJECT:" + id, id,
                amount, amount.negate(), availableAfter, frozenAfter, remark, now);
        return withdrawalMapper.selectByPrimaryKey(id);
    }

    @Transactional
    public OmsMerchantWithdrawal payout(Long id, WithdrawalPayoutParam param) {
        OmsMerchantWithdrawal withdrawal = id == null ? null : settlementDao.selectWithdrawalForUpdate(id);
        if (withdrawal == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        if (Integer.valueOf(STATUS_PAID).equals(withdrawal.getStatus())) {
            return withdrawal;
        }
        if (!Integer.valueOf(STATUS_APPROVED).equals(withdrawal.getStatus())) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        String channel = param == null ? null : trim(param.getChannel());
        String voucher = param == null ? null : trim(param.getVoucher());
        String remark = cap(param == null ? null : trim(param.getRemark()), 255);
        String tradeNo = payoutTradeNo(withdrawal);
        if ("offline".equals(channel)) {
            if (voucher == null) {
                throw new ApiException(SettlementErrorCode.PAYOUT_VOUCHER_REQUIRED);
            }
            return markPaid(withdrawal, channel, tradeNo, cap(voucher, 255), remark, currentOperator());
        }
        if (!"local".equals(channel)) {
            throw new ApiException(SettlementErrorCode.PAYOUT_CHANNEL_UNAVAILABLE);
        }
        PayoutChannel payoutChannel = payoutChannelProvider.getIfAvailable();
        if (payoutChannel == null) {
            throw new ApiException(SettlementErrorCode.PAYOUT_CHANNEL_UNAVAILABLE);
        }
        PayoutContext context = new PayoutContext();
        context.setWithdrawalId(withdrawal.getId());
        context.setWithdrawalNo(withdrawal.getWithdrawalNo());
        context.setMerchantId(withdrawal.getMerchantId());
        context.setAmount(withdrawal.getAmount());
        context.setPayoutTradeNo(tradeNo);
        boolean ok;
        String error = null;
        try {
            payoutChannel.ensureUsable();
            ok = payoutChannel.payout(context);
            if (!ok) {
                error = "通道返回失败 channel=" + payoutChannel.name();
            }
        } catch (RuntimeException e) {
            ok = false;
            error = cap(e.getClass().getName() + (e.getMessage() == null ? "" : ": " + e.getMessage()), 255);
        }
        if (!ok) {
            Date now = settlementDao.selectDbNow();
            settlementDao.updateWithdrawalLastError(id, error, now);
            return withdrawalMapper.selectByPrimaryKey(id);
        }
        return markPaid(withdrawal, channel, tradeNo, voucher == null ? null : cap(voucher, 255),
                remark, currentOperator());
    }

    public CommonPage<OmsMerchantWithdrawal> list(Long merchantId, Integer status, String startTime,
                                                  String endTime, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        return CommonPage.restPage(settlementDao.selectWithdrawals(merchantId, status,
                trim(startTime), trim(endTime)));
    }

    public OmsMerchantWithdrawal detail(Long merchantId, Long id) {
        if (merchantId == null) {
            return requireExists(id);
        }
        return requireOwned(merchantId, id);
    }

    private OmsMerchantWithdrawal markPaid(OmsMerchantWithdrawal withdrawal, String channel, String tradeNo,
                                           String voucher, String remark, String operator) {
        Date now = settlementDao.selectDbNow();
        Long merchantId = withdrawal.getMerchantId();
        BigDecimal amount = nvl(withdrawal.getAmount());
        if (settlementDao.markWithdrawalPaidCas(withdrawal.getId(), channel, tradeNo, voucher, operator,
                now, now) == 0) {
            OmsMerchantWithdrawal latest = withdrawalMapper.selectByPrimaryKey(withdrawal.getId());
            if (latest != null && Integer.valueOf(STATUS_PAID).equals(latest.getStatus())) {
                return latest;
            }
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        OmsMerchantBalance balance = settlementDao.selectBalanceForUpdate(merchantId);
        if (balance == null || nvl(balance.getFrozenAmount()).compareTo(amount) < 0) {
            throw new ApiException(SettlementErrorCode.WITHDRAWAL_STATUS_CONFLICT);
        }
        BigDecimal availableAfter = nvl(balance.getAvailableAmount());
        BigDecimal frozenAfter = nvl(balance.getFrozenAmount()).subtract(amount);
        balance.setFrozenAmount(frozenAfter);
        balance.setTotalWithdrawnAmount(nvl(balance.getTotalWithdrawnAmount()).add(amount));
        balance.setUpdateTime(now);
        balanceMapper.updateByPrimaryKey(balance);
        insertLedger(merchantId, "WITHDRAW_PAYOUT", "WITHDRAW_PAYOUT:" + withdrawal.getId(),
                withdrawal.getId(), ZERO, amount.negate(), availableAfter, frozenAfter,
                remark == null ? ("打款渠道 " + channel + " 流水 " + tradeNo) : remark, now);
        return withdrawalMapper.selectByPrimaryKey(withdrawal.getId());
    }

    private OmsMerchantWithdrawal requireExists(Long id) {
        if (id == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        OmsMerchantWithdrawal withdrawal = withdrawalMapper.selectByPrimaryKey(id);
        if (withdrawal == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        return withdrawal;
    }

    private OmsMerchantWithdrawal requireOwned(Long merchantId, Long id) {
        if (id == null || merchantId == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        OmsMerchantWithdrawal withdrawal = withdrawalMapper.selectByPrimaryKey(id);
        if (withdrawal == null || !merchantId.equals(withdrawal.getMerchantId())) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        return withdrawal;
    }

    private void insertLedger(Long merchantId, String entryType, String bizNo, Long withdrawalId,
                              BigDecimal availableDelta, BigDecimal frozenDelta,
                              BigDecimal availableAfter, BigDecimal frozenAfter, String remark, Date now) {
        OmsMerchantBalanceLedger ledger = new OmsMerchantBalanceLedger();
        ledger.setMerchantId(merchantId);
        ledger.setEntryType(entryType);
        ledger.setBizNo(bizNo);
        ledger.setWithdrawalId(withdrawalId);
        ledger.setAmount(availableDelta);
        ledger.setFrozenChange(frozenDelta);
        ledger.setAvailableAfter(availableAfter);
        ledger.setFrozenAfter(frozenAfter);
        ledger.setRemark(remark);
        ledger.setCreateTime(now);
        ledgerMapper.insert(ledger);
    }

    private static String payoutTradeNo(OmsMerchantWithdrawal withdrawal) {
        return "PO" + withdrawal.getWithdrawalNo() + "-1";
    }

    private static String newWithdrawalNo() {
        return String.format("WD%d%04d", System.currentTimeMillis(), ThreadLocalRandom.current().nextInt(10000));
    }

    /** 操作人取平台会话管理员用户名；无会话信息时退回登录 id。 */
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

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static String cap(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? ZERO : value;
    }
}
