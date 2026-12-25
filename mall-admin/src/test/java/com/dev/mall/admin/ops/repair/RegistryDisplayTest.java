package com.dev.mall.admin.ops.repair;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运维界面展示串净化（{@code RegistryDisplay.safe}）的三组用例（不启动容器）。
 *
 * <p>① 内部凭据头名、服务间内部路径、Markdown 记号都被替换掉（这正是要修的安全缺陷本身）；
 * ② {@code file:line} 形式的代码溯源原样保留（那是给开发者定位用的，不属于凭据）；
 * ③ 传入 null 时原样返回 null，不转成空串。
 */
class RegistryDisplayTest {

    @Test
    void redactsInternalCredentialShapeAndMarkers() {
        String raw = "生产触发口=/internal/ops/orders/timeout-cancel"
                + "（InternalOpsOrderMaintenanceController.java:50-73，X-Mall-Internal-Token + mall.ops.enabled 门控）⛔ **必须**";

        String safe = RegistryDisplay.safe(raw);

        assertThat(safe).as("内部口路径必须换掉").doesNotContain("/internal/");
        assertThat(safe).as("内部凭据头名必须换掉").doesNotContain("X-Mall-Internal-Token");
        assertThat(safe).as("记号族不进运维界面").doesNotContain("⛔").doesNotContain("**");
        assertThat(safe).contains("服务间内部口（仅服务端）").contains("服务间凭据（仅服务端）");
    }

    @Test
    void keepsDeveloperProvenanceUntouched() {
        String raw = "OmsPortalOrderServiceImpl.java:414-442 + PortalOrderDao.xml:36-61";

        assertThat(RegistryDisplay.safe(raw)).isEqualTo(raw);
    }

    @Test
    void nullStaysNull() {
        assertThat(RegistryDisplay.safe(null)).isNull();
    }
}
