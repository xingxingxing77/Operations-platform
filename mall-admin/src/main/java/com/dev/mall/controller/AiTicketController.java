package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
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

import java.util.List;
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

    /**
     * 允许换发运营票的后台权限名（{@code ums_resource.name}）。
     * 🔴 只放**已有**的营销模块资源；加名字要同时确认它在库里且绑到了运营角色上。
     */
    public static final List<String> OPERATIONS_PERMISSION_NAMES =
            List.of("优惠券管理", "限时购活动管理");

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
            return CommonResult.failed("未取到后台登录态");
        }
        if (!hasOperationsPermission(user)) {
            return CommonResult.failed("当前账号没有营销权限（" + String.join(" / ", OPERATIONS_PERMISSION_NAMES)
                    + "），不能换发运营 AI 票");
        }
        return portalAiTicketClient.operator(new AiTicketOperatorRequest(user.getId()));
    }

    /**
     * 权限串形如 {@code "13:优惠券管理"}（{@code UmsAdminServiceImpl:109} 的拼法），取冒号后面的**名字**部分比。
     * 名字两侧可能有空格（种子里 id 9 那条就叫 {@code " 订单退货申请管理"}）⇒ {@code trim}。
     */
    static boolean hasOperationsPermission(UserDto user) {
        List<String> permissions = user == null ? null : user.getPermissionList();
        if (permissions == null || permissions.isEmpty()) {
            return false;
        }
        for (String raw : permissions) {
            if (raw == null) {
                continue;
            }
            int colon = raw.indexOf(':');
            String name = (colon < 0 ? raw : raw.substring(colon + 1)).trim();
            if (OPERATIONS_PERMISSION_NAMES.contains(name)) {
                return true;
            }
        }
        return false;
    }
}
