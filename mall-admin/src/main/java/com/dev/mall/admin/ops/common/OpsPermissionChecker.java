package com.dev.mall.admin.ops.common;

import com.dev.mall.common.dto.UserDto;

import java.util.List;

/**
 * ops 审批/执行资源位检查器（R2 方案 A）。
 *
 * <p>拆成两个独立资源位，替代复用营销资源位的 {@code AiOperationsPermission}：
 * <ul>
 *   <li>{@link Kind#APPROVE}：修复计划的 precheck / approval-challenge / approve / reject / 建计划；</li>
 *   <li>{@link Kind#EXECUTE}：计划执行与其余 ops 写口（诊断/事件/工作流/dry-run）。</li>
 * </ul>
 *
 * <p>权限串形如 {@code "id:名称"}（见 {@code UmsAdminServiceImpl}）；本类只按名称匹配，
 * 失败关闭：无会话、空列表、无对应名称一律 false。
 */
public final class OpsPermissionChecker {

    public static final String APPROVE_RESOURCE = "运维审批";
    public static final String EXECUTE_RESOURCE = "运维执行";

    public enum Kind {
        APPROVE, EXECUTE
    }

    private OpsPermissionChecker() {
    }

    public static boolean granted(UserDto user, Kind kind) {
        if (user == null) {
            return false;
        }
        List<String> permissions = user.getPermissionList();
        if (permissions == null || permissions.isEmpty()) {
            return false;
        }
        String name = kind == Kind.APPROVE ? APPROVE_RESOURCE : EXECUTE_RESOURCE;
        for (String permission : permissions) {
            if (permission == null) {
                continue;
            }
            if (permission.equals(name) || permission.endsWith(":" + name)) {
                return true;
            }
        }
        return false;
    }

    public static String denyMessage() {
        return "OPS_PERMISSION_DENIED: 需要资源位「" + APPROVE_RESOURCE + "」或「" + EXECUTE_RESOURCE + "」";
    }
}
