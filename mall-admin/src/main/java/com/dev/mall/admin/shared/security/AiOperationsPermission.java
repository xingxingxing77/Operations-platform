package com.dev.mall.admin.shared.security;

import com.dev.mall.common.dto.UserDto;

import java.util.List;

/**
 * AI 营销运营能力的唯一权限校验入口。
 *
 * <p>规则：管理员账号只要拥有创建优惠券或限时购活动的权限，就允许使用 AI 营销能力（换票等动作都走这一条判断）。
 * 只挂 {@code ums_resource} 里已有的营销模块资源（「优惠券管理」「限时购活动管理」），不为该功能新增资源行。
 *
 * <p>权限串由 {@code UmsAdminServiceImpl} 在登录时拼成 {@code 资源id:资源名}（如 {@code "13:优惠券管理"}），
 * 因此这里按冒号后的资源名匹配，不能拿 {@code ai:operations} 这类 scope 串去比对
 * （那会被拆成 id=ai、name=operations 而匹配不上）。scope 由服务端签发，权限判断只认资源名。
 *
 * <p>权限列表是登录时写入 Sa-Token 会话的那一份：角色/资源绑定变更后要重新登录才会生效。
 */
public final class AiOperationsPermission {

    /** 允许使用 AI 营销能力的后台权限名（{@code ums_resource.name}）。新增前需确认该资源已存在于库中并已绑定到运营角色。 */
    public static final List<String> PERMISSION_NAMES = List.of("优惠券管理", "限时购活动管理");

    private AiOperationsPermission() {
    }

    /** 拒绝时的对外提示：不止说"失败"，要指出缺哪些权限，运营才知道找谁开通。 */
    public static String denyMessage() {
        return "OPS_PERMISSION_DENIED: 当前账号没有营销权限（" + String.join(" / ", PERMISSION_NAMES) + "），不能使用 AI 营销能力";
    }

    /**
     * 权限串形如 {@code "13:优惠券管理"}：取冒号后面的名字比较。名字两侧可能有空格
     * （如 {@code " 订单退货申请管理"}），故先 {@code trim}。
     * 失败关闭：无会话（null）、空列表、无命中都返回 false。
     */
    public static boolean granted(UserDto user) {
        List<String> permissions = user == null ? null : user.getPermissionList();
        if (permissions == null || permissions.isEmpty()) {
            return false;
        }
        for (String raw : permissions) {
            if (raw == null) {
                continue;
            }
            int colon = raw.indexOf(':');
            if (PERMISSION_NAMES.contains((colon < 0 ? raw : raw.substring(colon + 1)).trim())) {
                return true;
            }
        }
        return false;
    }
}
