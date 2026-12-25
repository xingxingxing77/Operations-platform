package com.dev.mall.admin.merchant.account.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.merchant.account.dto.MerchantAuditLog;

/**
 * 商家操作审计日志服务（B-MT6）：拦截器在商家面写请求结束后落一行；
 * 平台只读口按条件分页查询。
 */
public interface MerchantAuditService {

    /**
     * 追加一条商家操作审计：身份只从 {@link MerchantContext} 拿（谁/哪个商家），
     * action 由控制器#方法给出，targetId 由路径变量或批量 ids 给出。
     *
     * <p>写入异常只记告警、不影响已完成的响应（调用方已把响应写出）。
     */
    void record(MerchantContext.Identity identity, String action, String targetId, int httpStatus);

    /** 平台读口分页查询：条件均可空，按 create_time DESC, id DESC。 */
    CommonPage<MerchantAuditLog> list(Long merchantId, String operatorUsername, String action,
                                      String targetId, Integer pageSize, Integer pageNum);
}
