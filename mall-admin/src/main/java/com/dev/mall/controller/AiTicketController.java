package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.AiOperationsPermission;
import com.dev.mall.dto.AiTicketOperatorRequest;
import com.dev.mall.feign.PortalAiTicketClient;
import com.dev.mall.service.UmsAdminService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * 运营 AI 票的换票口（批77-3，(a2) 裁决的另一半）。
 *
 * <p>🔴 **落后台登录态**（{@code /ai/**}，⛔ 不在 {@code /internal/**} 里）：浏览器只打这一条，
 * 内部凭据由 {@link PortalAiTicketClient} 在服务端带上（admin 仓的结构判据 {@code no-internal-token.test.mjs}
 * 正卡着"浏览器产物里不许出现内部凭据"）。
 *
 * <p>🔴 **权限门挂在已有的营销资源上**：{@code ums_resource} 里现存「优惠券管理」（种子 id 13）与
 * 「限时购活动管理」（id 15），两者都在**营销模块**（{@code ums_resource_category} = 3）。
 * 口径 = **手上能建券/建活动，才允许让 AI 出一份建议**；
 * ⛔ 不为这个功能新造一条 {@code ums_resource}（那是种子数据，改它归用户/DBA）。
 *
 * <p>⚠️ 权限串来自登录时写进会话的 {@code UserDto.permissionList}（形如 {@code "13:优惠券管理"}）⇒
 * **改绑角色后要重新登录**才生效。
 *
 * <p>🔴 **失败关闭**：取不到会话、权限列表为空、或没有任何命中 ⇒ 一律拒，且**不转调 portal**
 * （⛔ 绝不"取不到权限就当放行"）。
 */
@Controller
@Tag(name = "AiTicketController", description = "AI 短期票换发（运营）")
@RequestMapping("/ai")
public class AiTicketController {

    @Autowired
    private UmsAdminService umsAdminService;
    @Autowired
    private PortalAiTicketClient portalAiTicketClient;

    @Operation(summary = "换发运营 AI 短期票（需后台登录态 + 营销权限；scope 由服务端签发）")
    @RequestMapping(value = "/ticket", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> ticket() {
        UserDto user = umsAdminService.getCurrentUserDto();
        if (user == null || user.getId() == null) {
            return CommonResult.failed("OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(AiOperationsPermission.denyMessage());
        }
        return portalAiTicketClient.operator(new AiTicketOperatorRequest(user.getId(), null));
    }
}
