package com.dev.mall.demo.dto;

import com.dev.mall.common.log.SensitiveField;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 用户登录参数
 */
@Getter
@Setter
public class UmsAdminLoginParam {
    @Schema(title = "用户名", required = true)
    private String username;
    @Schema(title = "密码", required = true)
    @SensitiveField
    private String password;
}
