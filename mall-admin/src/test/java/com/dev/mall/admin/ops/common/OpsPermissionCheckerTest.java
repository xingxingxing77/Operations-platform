package com.dev.mall.admin.ops.common;

import com.dev.mall.admin.ops.common.OpsPermissionChecker;

import com.dev.mall.common.dto.UserDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R2 权限资源位检查器：审批/执行分档 + 失败关闭（纯静态，零容器）。
 */
class OpsPermissionCheckerTest {

    private static UserDto user(String... permissions) {
        return UserDto.builder().id(9L).username("probe")
                .permissionList(new ArrayList<>(Arrays.asList(permissions))).build();
    }

    @Test
    @DisplayName("无会话 / 空权限串：两档都拒绝")
    void missingUserOrEmptyListDeniesBothKinds() {
        assertThat(OpsPermissionChecker.granted(null, OpsPermissionChecker.Kind.APPROVE)).isFalse();
        assertThat(OpsPermissionChecker.granted(null, OpsPermissionChecker.Kind.EXECUTE)).isFalse();
        UserDto empty = UserDto.builder().id(9L).username("probe")
                .permissionList(new ArrayList<>()).build();
        assertThat(OpsPermissionChecker.granted(empty, OpsPermissionChecker.Kind.APPROVE)).isFalse();
        assertThat(OpsPermissionChecker.granted(empty, OpsPermissionChecker.Kind.EXECUTE)).isFalse();
    }

    @Test
    @DisplayName("分档互斥：只有审批权 / 只有执行权")
    void approveAndExecuteAreSeparate() {
        UserDto approveOnly = user("99:运维审批");
        assertThat(OpsPermissionChecker.granted(approveOnly, OpsPermissionChecker.Kind.APPROVE)).isTrue();
        assertThat(OpsPermissionChecker.granted(approveOnly, OpsPermissionChecker.Kind.EXECUTE)).isFalse();

        UserDto executeOnly = user("100:运维执行");
        assertThat(OpsPermissionChecker.granted(executeOnly, OpsPermissionChecker.Kind.APPROVE)).isFalse();
        assertThat(OpsPermissionChecker.granted(executeOnly, OpsPermissionChecker.Kind.EXECUTE)).isTrue();
    }

    @Test
    @DisplayName("兼容纯名称权限串（无 id 前缀）")
    void bareResourceNameIsAccepted() {
        UserDto bare = user(OpsPermissionChecker.APPROVE_RESOURCE);
        assertThat(OpsPermissionChecker.granted(bare, OpsPermissionChecker.Kind.APPROVE)).isTrue();
        assertThat(OpsPermissionChecker.granted(bare, OpsPermissionChecker.Kind.EXECUTE)).isFalse();
    }

    @Test
    @DisplayName("旧营销资源位不再被当作 ops 权限")
    void legacyMarketingPermissionNoLongerGrantsOps() {
        UserDto legacy = user("13:优惠券管理", "14:限时购活动管理");
        assertThat(OpsPermissionChecker.granted(legacy, OpsPermissionChecker.Kind.APPROVE)).isFalse();
        assertThat(OpsPermissionChecker.granted(legacy, OpsPermissionChecker.Kind.EXECUTE)).isFalse();
    }

    @Test
    @DisplayName("拒因带稳定机器码前缀")
    void denyMessageCarriesStablePrefix() {
        assertThat(OpsPermissionChecker.denyMessage()).startsWith("OPS_PERMISSION_DENIED");
    }
}
