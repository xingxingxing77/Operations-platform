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
 * 运营 AI 短期票的换票接口（浏览器直接调用的一层）。
 *
 * <p>接口挂在后台登录态下（{@code /ai/**}，不在 {@code /internal/**} 里）：浏览器只打这一条，
 * 内部凭据由 {@link PortalAiTicketClient} 在服务端携带，浏览器产物里不出现内部凭据。
 *
 * <p>权限复用 {@code ums_resource} 里已有的营销资源（优惠券管理、限时购活动管理，
 * 同属 {@code ums_resource_category} 的营销分类）：手上能建券或建活动，才允许让 AI 出一份建议；
 * 不为该功能新增 {@code ums_resource} 记录（那是种子数据）。
 *
 * <p>权限串来自登录时写进会话的 {@code UserDto.permissionList}（形如 {@code "13:优惠券管理"}），
 * 因此改绑角色后要重新登录才生效。
 *
 * <p>失败关闭：取不到会话、权限列表为空、或没有任何权限命中时一律拒绝，且不转调 portal ——
 * 绝不"取不到权限就当放行"。
 */
@Controller
@Tag(name = "AiTicketController", description = "AI 短期票换发（运营）")
@RequestMapping("/ai")
public class AiTicketController {

    @Autowired
    private UmsAdminService umsAdminService;
    @Autowired
    private PortalAiTicketClient portalAiTicketClient;

    /** 校验后台登录态与营销权限后，向 portal 换发一张运营 AI 短期票。 */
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
