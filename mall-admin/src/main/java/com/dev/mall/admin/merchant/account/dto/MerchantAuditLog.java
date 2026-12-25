package com.dev.mall.admin.merchant.account.dto;

import java.util.Date;

/**
 * 商家操作审计日志行（B-MT6）：谁、哪个商家、什么动作、对象 id、结果状态、时间。
 *
 * <p>来源表 {@code ums_merchant_audit_log}；只由商家面写请求的拦截器在请求结束后落一行，
 * 平台读口 {@code GET /admin/merchant/audit} 只读不写。
 */
public class MerchantAuditLog {

    private Long id;
    /** 当前商家令牌上下文里的商家 id（不采信请求参数）。 */
    private Long merchantId;
    /** 操作人账号主键 id（ums_merchant_user.id）。 */
    private Long operatorUserId;
    /** 操作人账号名（ums_merchant_user.username）。 */
    private String operatorUsername;
    /** 动作：控制器简名#方法名，例如 MerchantProductController#update。 */
    private String action;
    /** 对象 id：路径变量（id/pid/skuId）或批量 ids 参数，截断到 255 字符。 */
    private String targetId;
    /** 请求最终 HTTP 状态（200=业务成功；4xx/5xx 为被拒）。 */
    private Integer httpStatus;
    private Date createTime;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public Long getOperatorUserId() {
        return operatorUserId;
    }

    public void setOperatorUserId(Long operatorUserId) {
        this.operatorUserId = operatorUserId;
    }

    public String getOperatorUsername() {
        return operatorUsername;
    }

    public void setOperatorUsername(String operatorUsername) {
        this.operatorUsername = operatorUsername;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getTargetId() {
        return targetId;
    }

    public void setTargetId(String targetId) {
        this.targetId = targetId;
    }

    public Integer getHttpStatus() {
        return httpStatus;
    }

    public void setHttpStatus(Integer httpStatus) {
        this.httpStatus = httpStatus;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }
}
