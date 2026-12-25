package com.dev.mall.admin.merchant.account.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.merchant.account.dao.MerchantAuditDao;
import com.dev.mall.admin.merchant.account.dto.MerchantAuditLog;
import com.dev.mall.admin.merchant.account.service.MerchantAuditService;
import com.github.pagehelper.PageHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.List;

/**
 * 商家操作审计日志服务实现（B-MT6）。
 *
 * <p>写入是旁路账：失败只告警不抛回业务响应；查库用显式列别名，空条件不过滤。
 */
@Service
public class MerchantAuditServiceImpl implements MerchantAuditService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantAuditServiceImpl.class);
    private static final int MAX_TARGET_ID = 255;

    private final MerchantAuditDao auditDao;

    public MerchantAuditServiceImpl(MerchantAuditDao auditDao) {
        this.auditDao = auditDao;
    }

    @Override
    public void record(MerchantContext.Identity identity, String action, String targetId, int httpStatus) {
        if (identity == null || identity.getMerchantId() == null || identity.getMerchantUserId() == null) {
            return;
        }
        try {
            MerchantAuditLog row = new MerchantAuditLog();
            row.setMerchantId(identity.getMerchantId());
            row.setOperatorUserId(identity.getMerchantUserId());
            row.setOperatorUsername(identity.getUsername());
            row.setAction(action);
            row.setTargetId(truncate(targetId));
            row.setHttpStatus(httpStatus);
            row.setCreateTime(new Date());
            auditDao.insert(row);
        } catch (RuntimeException e) {
            LOGGER.warn("商家操作审计写入失败 action={} merchantId={} err={}",
                    action, identity.getMerchantId(), e.toString());
        }
    }

    @Override
    public CommonPage<MerchantAuditLog> list(Long merchantId, String operatorUsername, String action,
                                             String targetId, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        List<MerchantAuditLog> rows = auditDao.selectPage(merchantId, operatorUsername, action, targetId);
        return CommonPage.restPage(rows);
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= MAX_TARGET_ID ? trimmed : trimmed.substring(0, MAX_TARGET_ID);
    }
}
