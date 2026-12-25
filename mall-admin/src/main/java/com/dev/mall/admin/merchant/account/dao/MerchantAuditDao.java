package com.dev.mall.admin.merchant.account.dao;

import com.dev.mall.admin.merchant.account.dto.MerchantAuditLog;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 商家操作审计日志的持久层。表 {@code ums_merchant_audit_log} 由
 * {@code document/sql/upgrade-merchant-mt6.sql} 建（B-MT6，schema-changes #48）。
 *
 * <p>只追加：写请求结束后插一行；平台读口按商家/操作人/动作/对象 id 过滤，时间倒序。
 */
public interface MerchantAuditDao {

    /** 追加一条审计行；返回影响行数。 */
    int insert(MerchantAuditLog row);

    /**
     * 平台读口的分页查询（调用方用 PageHelper 分页）：空条件不参与过滤，时间倒序、同秒按 id 倒序。
     */
    List<MerchantAuditLog> selectPage(@Param("merchantId") Long merchantId,
                                      @Param("operatorUsername") String operatorUsername,
                                      @Param("action") String action,
                                      @Param("targetId") String targetId);
}
