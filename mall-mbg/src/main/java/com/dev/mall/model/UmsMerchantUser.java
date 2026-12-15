package com.dev.mall.model;

import com.dev.mall.common.log.SensitiveField;

import java.io.Serializable;
import java.util.Date;

/**
 * 商家后台账号，对应 {@code ums_merchant_user}（B-MT1 / D123）。
 *
 * <p>与平台 {@code ums_admin} 分表：商家令牌永远拿不到平台权限是结构保证；
 * password 只存 BCrypt 散列，读接口不得回显。
 */
public class UmsMerchantUser implements Serializable {

    private Long id;

    private Long merchantId;

    private String username;

    @SensitiveField
    private String password;

    private String nickName;

    /** OWNER / OPERATOR；第一版只区分 OWNER 与 OPERATOR，权限差异由后续批次收敛。 */
    private String role;

    /** 0 禁用 / 1 启用。 */
    private Integer status;

    private Date createTime;

    private Date loginTime;

    private static final long serialVersionUID = 1L;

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

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getNickName() {
        return nickName;
    }

    public void setNickName(String nickName) {
        this.nickName = nickName;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }

    public Date getLoginTime() {
        return loginTime;
    }

    public void setLoginTime(Date loginTime) {
        this.loginTime = loginTime;
    }
}
