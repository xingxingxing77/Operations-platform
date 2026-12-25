package com.dev.mall.admin.merchant.settlement.service;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.shared.SettlementErrorCode;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.admin.merchant.settlement.dto.InvoiceApplyParam;
import com.dev.mall.admin.merchant.settlement.dto.InvoiceIssueParam;
import com.dev.mall.admin.merchant.settlement.dto.InvoiceRejectParam;
import com.dev.mall.model.OmsMerchantInvoice;
import com.dev.mall.model.OmsMerchantStatement;
import com.github.pagehelper.PageHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * B-MT9-4 佣金/服务费发票申请与平台处理：0 待开票、1 已开票、2 已拒绝。
 *
 * <p>申请时锁住月结单行串行化同商家同月申请，金额取月结单净服务费；被拒绝后可重新申请。
 */
@Service
public class MerchantInvoiceService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantInvoiceService.class);
    private static final Pattern MONTH_PATTERN = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");
    private static final int STATUS_PENDING = 0;
    private static final int STATUS_ISSUED = 1;
    private static final int STATUS_REJECTED = 2;
    private static final String INVOICE_TYPE = "COMMISSION_SERVICE_FEE";

    @Autowired
    private MerchantSettlementDao settlementDao;

    @Transactional
    public OmsMerchantInvoice apply(Long merchantId, InvoiceApplyParam param) {
        if (merchantId == null || param == null || param.getStatementId() == null) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        String title = trim(param.getTitle());
        if (title == null || title.length() > 200) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        String taxNo = trim(param.getTaxNo());
        if (taxNo != null && taxNo.length() > 64) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        OmsMerchantStatement statement = settlementDao.selectStatementForUpdateById(param.getStatementId(), merchantId);
        if (statement == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        BigDecimal amount = nvl(statement.getNetServiceCharge());
        if (amount.signum() <= 0) {
            throw new ApiException(SettlementErrorCode.INVOICE_AMOUNT_ZERO);
        }
        if (settlementDao.countActiveInvoices(merchantId, statement.getStatementMonth()) > 0) {
            throw new ApiException(SettlementErrorCode.INVOICE_ALREADY_EXISTS);
        }
        Date now = settlementDao.selectDbNow();
        for (int attempt = 0; attempt < 3; attempt++) {
            OmsMerchantInvoice row = new OmsMerchantInvoice();
            row.setInvoiceNo(newInvoiceNo());
            row.setMerchantId(merchantId);
            row.setStatementId(statement.getId());
            row.setStatementMonth(statement.getStatementMonth());
            row.setInvoiceType(INVOICE_TYPE);
            row.setAmount(amount);
            row.setTitle(title);
            row.setTaxNo(taxNo);
            row.setStatus(STATUS_PENDING);
            row.setApplyTime(now);
            row.setCreateTime(now);
            row.setUpdateTime(now);
            try {
                settlementDao.insertInvoice(row);
                return settlementDao.selectInvoiceById(row.getId());
            } catch (DuplicateKeyException e) {
                LOGGER.warn("发票申请单号撞唯一键，重试 attempt={} merchantId={} statementMonth={}",
                        attempt + 1, merchantId, statement.getStatementMonth());
            }
        }
        LOGGER.error("发票申请单号生成连续失败 merchantId={} statementMonth={}",
                merchantId, statement.getStatementMonth());
        throw new ApiException(SettlementErrorCode.INVOICE_NO_GENERATE_FAILED);
    }

    public CommonPage<OmsMerchantInvoice> list(Long merchantId, String month, Integer status,
                                               Integer pageSize, Integer pageNum) {
        String normalizedMonth = normalizeFilterMonth(month);
        if (status != null && status != STATUS_PENDING && status != STATUS_ISSUED && status != STATUS_REJECTED) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        return CommonPage.restPage(settlementDao.selectInvoices(merchantId, normalizedMonth, status));
    }

    public OmsMerchantInvoice detailForMerchant(Long merchantId, Long id) {
        if (id == null || merchantId == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        OmsMerchantInvoice row = settlementDao.selectInvoiceById(id);
        if (row == null || !merchantId.equals(row.getMerchantId())) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        return row;
    }

    public OmsMerchantInvoice detailForPlatform(Long id) {
        OmsMerchantInvoice row = id == null ? null : settlementDao.selectInvoiceById(id);
        if (row == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        return row;
    }

    @Transactional
    public OmsMerchantInvoice issue(Long id, InvoiceIssueParam param) {
        OmsMerchantInvoice invoice = id == null ? null : settlementDao.selectInvoiceForUpdate(id);
        if (invoice == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        if (!Integer.valueOf(STATUS_PENDING).equals(invoice.getStatus())) {
            throw new ApiException(SettlementErrorCode.INVOICE_STATUS_CONFLICT);
        }
        String code = trim(param == null ? null : param.getInvoiceCode());
        String number = trim(param == null ? null : param.getInvoiceNumber());
        if (code == null || number == null || code.length() > 64 || number.length() > 64) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        String fileUrl = cap(trim(param.getInvoiceFileUrl()), 500);
        String remark = cap(trim(param.getRemark()), 255);
        Date now = settlementDao.selectDbNow();
        int updated = settlementDao.issueInvoiceCas(id, code, number, fileUrl, currentOperator(), now, remark, now);
        if (updated == 0) {
            throw new ApiException(SettlementErrorCode.INVOICE_STATUS_CONFLICT);
        }
        return settlementDao.selectInvoiceById(id);
    }

    @Transactional
    public OmsMerchantInvoice reject(Long id, InvoiceRejectParam param) {
        OmsMerchantInvoice invoice = id == null ? null : settlementDao.selectInvoiceForUpdate(id);
        if (invoice == null) {
            throw new ApiException(MerchantErrorCode.SETTLEMENT_NOT_FOUND);
        }
        if (!Integer.valueOf(STATUS_PENDING).equals(invoice.getStatus())) {
            throw new ApiException(SettlementErrorCode.INVOICE_STATUS_CONFLICT);
        }
        String remark = cap(trim(param == null ? null : param.getRemark()), 255);
        Date now = settlementDao.selectDbNow();
        int updated = settlementDao.rejectInvoiceCas(id, currentOperator(), now, remark, now);
        if (updated == 0) {
            throw new ApiException(SettlementErrorCode.INVOICE_STATUS_CONFLICT);
        }
        return settlementDao.selectInvoiceById(id);
    }

    private static String normalizeFilterMonth(String month) {
        if (month == null || month.isBlank()) {
            return null;
        }
        String trimmed = month.trim();
        if (!MONTH_PATTERN.matcher(trimmed).matches()) {
            throw new ApiException(SettlementErrorCode.STATEMENT_MONTH_INVALID);
        }
        return trimmed;
    }

    private static String newInvoiceNo() {
        return String.format("INV%d%04d", System.currentTimeMillis(), ThreadLocalRandom.current().nextInt(10000));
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
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }
}
