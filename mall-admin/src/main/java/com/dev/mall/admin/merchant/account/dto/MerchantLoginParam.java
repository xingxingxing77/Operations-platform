package com.dev.mall.admin.merchant.account.dto;

import com.dev.mall.common.log.SensitiveField;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 商家登录参数。请求体里即使带了 {@code merchantId} 也只接收不采信——
 * 商家归属一律从账号表 {@code ums_merchant_user} 反查（M1-01/N01）。
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class MerchantLoginParam {

    @NotEmpty
    @Schema(title = "商家账号用户名", required = true)
    private String username;

    @NotEmpty
    @SensitiveField
    @Schema(title = "密码", required = true)
    private String password;

    /** 兼容旧前端/防伪造探针：服务端忽略该字段，不参与认证与归属判断。 */
    @Schema(title = "忽略字段：服务端不采信自报 merchantId", hidden = true)
    private Long merchantId;
}
