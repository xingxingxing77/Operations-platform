package com.dev.mall.admin.merchant.account.dto;

import com.dev.mall.common.log.SensitiveField;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 商家注册参数（POST /merchant/register）。
 *
 * <p>注册即登录：校验通过后创建 {@code status=1（正常）} 的商家与 {@code role=OWNER} 的商家账号，
 * 并直接签发商家令牌；用户名在 {@code ums_merchant_user} 全局唯一。
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class MerchantRegisterParam {

    @NotBlank(message = "店铺名称不能为空")
    @Size(max = 100, message = "店铺名称不能超过 100 个字符")
    @Schema(title = "店铺名称", required = true)
    private String name;

    @NotBlank(message = "联系人不能为空")
    @Size(max = 50, message = "联系人不能超过 50 个字符")
    @Schema(title = "联系人", required = true)
    private String contactName;

    @NotBlank(message = "联系电话不能为空")
    @Pattern(regexp = "^[0-9+\\-\\s]{6,32}$", message = "联系电话格式不正确")
    @Schema(title = "联系电话", required = true)
    private String contactPhone;

    @NotBlank(message = "用户名不能为空")
    @Pattern(regexp = "^[A-Za-z0-9_.-]{3,64}$", message = "用户名需为 3-64 位字母、数字或 _ . -")
    @Schema(title = "登录用户名", required = true)
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需为 6-64 位")
    @SensitiveField
    @Schema(title = "登录密码", required = true)
    private String password;
}
