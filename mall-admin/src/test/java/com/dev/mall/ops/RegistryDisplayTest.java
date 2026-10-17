package com.dev.mall.ops;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-D104-{@code WO-8}：展示串净化的三格（无容器）。
 *
 * <p>① 凭据头名 + 内部口路径 + 记号族都被换掉（安全缺陷的本体）；② **`file:line` 溯源保留**（那是给开发者看的，
 * 不属于凭据面）；③ null 原样（⛔ 造一个空串）。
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
