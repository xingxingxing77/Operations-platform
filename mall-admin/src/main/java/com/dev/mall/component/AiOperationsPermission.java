package com.dev.mall.component;

import com.dev.mall.common.dto.UserDto;

import java.util.List;

/**
 * A6.2 运营能力的**唯一权限门**（批77-3 建、批77-4 抽出共用）。
 *
 * <p>口径 = **手上能建券/建活动，才允许使用 AI 营销能力**（换票、落库都用这一条）。
 * 挂的是 {@code ums_resource} 里**已有**的营销模块资源（种子 id 13「优惠券管理」、id 15「限时购活动管理」）
 * ⇒ ⛔ 不为这个功能新增 {@code ums_resource} 行（那是种子数据，改它归用户/DBA）。
 *
 * <p>🔴 权限串的拼法在 {@code UmsAdminServiceImpl:109}：{@code item.getId() + ":" + item.getName()}，
 * 形如 {@code "13:优惠券管理"} —— 所以**不能**去列表里找 {@code ai:operations} 这种 scope 串
 * （那会把 {@code "ai:operations"} 解析成 id={@code ai}、name={@code operations}）。
 * 门按**资源名**判，scope 由服务端签发。
 *
 * <p>⚠️ 权限串是**登录时**写进 Sa-Token 会话的那一份 ⇒ 角色/资源改绑后要**重新登录**才生效。
 */
public final class AiOperationsPermission {

    /** 允许使用 AI 营销能力的后台权限名（{@code ums_resource.name}）。加名字要同时确认它在库里且绑到了运营角色上。 */
    public static final List<String> PERMISSION_NAMES = List.of("优惠券管理", "限时购活动管理");

    private AiOperationsPermission() {
    }

    /** 拒绝时对外说的话：⛔ 不只是"失败"，要说清**缺什么**，运营才知道去找谁开。 */
    public static String denyMessage() {
        return "OPS_PERMISSION_DENIED: 当前账号没有营销权限（" + String.join(" / ", PERMISSION_NAMES) + "），不能使用 AI 营销能力";
    }

    /**
     * 权限串形如 {@code "13:优惠券管理"}：取冒号后面的**名字**比较。名字两侧可能有空格
     * （种子里 id 9 那条就叫 {@code " 订单退货申请管理"}）⇒ {@code trim}。
     * 🔴 失败关闭：无会话（null）、空列表、无命中都返回 false。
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
