package com.dev.mall.controller;

import cn.hutool.json.JSON;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONUtil;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-D104-{@code WO-5}：契约归一的两个纯函数（无容器）。
 *
 * <p>① 证据 `source_type`（03 §3.2 枚举 1~4）→ `kind`；② `verify_result` 里历史落库的 `pass:"pass"|"fail"`
 * 在**读面**翻成布尔（否则前端把字符串 `"fail"` 当 truthy，会把「校验没过」渲染成「校验过了」）。
 */
class OpsVoNormalizersTest {

    @Test
    void evidenceSourceTypeMapsToStableKind() {
        assertThat(OpsIncidentController.kindOf(1)).isEqualTo("db_snapshot");
        assertThat(OpsIncidentController.kindOf(2)).isEqualTo("external_api");
        assertThat(OpsIncidentController.kindOf(3)).isEqualTo("rag");
        assertThat(OpsIncidentController.kindOf(4)).isEqualTo("audit");
        assertThat(OpsIncidentController.kindOf(9)).as("未登记的 source_type ⛔ 编一个 kind").isNull();
        assertThat(OpsIncidentController.kindOf(null)).isNull();
    }

    @Test
    void verifyResultPassBecomesBooleanOnTheReadPath() {
        JSON parsed = JSONUtil.parse("[{\"invariant_id\":\"V1\",\"pass\":\"pass\",\"actual\":{\"status\":1}},"
                + "{\"invariant_id\":\"V2\",\"pass\":\"fail\",\"actual\":{}},"
                + "{\"invariant_id\":\"V4\",\"pass\":true,\"actual\":{}}]");

        JSONArray out = (JSONArray) OpsRepairPlanController.normalizeVerifyResult(parsed);

        assertThat(out.getJSONObject(0).getBool("pass")).as("\"pass\" ⇒ true").isTrue();
        assertThat(out.getJSONObject(1).getBool("pass")).as("\"fail\" ⇒ false").isFalse();
        assertThat(out.getJSONObject(2).getBool("pass")).as("已是布尔 ⇒ 不动").isTrue();
    }

    @Test
    void nonArrayVerifyResultIsLeftAlone() {
        assertThat(OpsRepairPlanController.normalizeVerifyResult(null)).isNull();
        JSON obj = JSONUtil.parse("{\"pass\":\"pass\"}");
        assertThat(OpsRepairPlanController.normalizeVerifyResult(obj)).isSameAs(obj);
    }
}
