package com.dev.mall.admin.comment.controller;

import com.dev.mall.admin.comment.controller.AdminCommentController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalCommentAiClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 后台接口 {@code POST /comment/{id}/ai-reply-suggestion} 对"转调失败"各种响应形状的验证。
 *
 * <p>这条链路里"AI 回复文本质量对不对"归 mall-ai 与 portal 侧测试；这里守护的是：
 * <b>拿不到响应时绝不允许构造一个 ok=true 的空壳</b>——运营看到的"成功"若是空的或被截断的草稿，
 * 比"没起草成"危害更大（草稿会被复制进真实客服对话）。三个失败场景各配一条成功透传的正向对照。
 *
 * <p>夹具形状：控制器是字段注入，用 {@link ReflectionTestUtils} 把 Feign 桩塞进去；
 * 不起 Spring 上下文，保持纯 mock 单测的秒级速度（起上下文会把这类用例的成本从秒级抬到分钟级）。
 */
class AdminCommentAiReplySuggestionTest {

    private PortalCommentAiClient client;
    private AdminCommentController controller;

    @BeforeEach
    void setUp() {
        client = mock(PortalCommentAiClient.class);
        controller = new AdminCommentController();
        ReflectionTestUtils.setField(controller, "portalCommentAiClient", client);
    }

    private static Map<String, Object> payload(boolean ok, String text, String reason) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", ok);
        data.put("suggestedReply", text);
        data.put("reason", reason);
        return data;
    }

    @Test
    @DisplayName("转调返回 null ⇒ ok=false + reason=no-response，⛔ 不许回 ok=true 的空壳")
    void noResponseNeverBecomesSuccess() {
        when(client.replySuggestion(7001L)).thenReturn(null);

        CommonResult<Map<String, Object>> got = controller.aiReplySuggestion(7001L);
        Map<String, Object> data = got.getData();

        assertNotNull(data, "失败也要有一个可对账的载荷，不许 data 空着让前端猜");
        assertEquals(7001L, ((Number) data.get("commentId")).longValue());
        assertFalse((Boolean) data.get("ok"), "没拿到响应就是没起草成");
        assertEquals("no-response", data.get("reason"));
    }

    @Test
    @DisplayName("转调成功但 data 为 null ⇒ 与 null 响应同形（no-response），⛔ 不补一个空草稿")
    void nullDataIsTreatedAsNoResponse() {
        when(client.replySuggestion(7002L)).thenReturn(CommonResult.success(null));

        Map<String, Object> data = controller.aiReplySuggestion(7002L).getData();

        assertFalse((Boolean) data.get("ok"));
        assertEquals("no-response", data.get("reason"));
        assertFalse(data.containsKey("suggestedReply"), "没有草稿就不许出现这个键，哪怕值是空串");
    }

    @Test
    @DisplayName("阳性对照：对面回 ok=true ⇒ 文本逐字透传（守卫不许把成功的草稿也吃掉）")
    void acceptedDraftPassesThroughVerbatim() {
        when(client.replySuggestion(7003L))
                .thenReturn(CommonResult.success(payload(true, "感谢认可，物流问题已反馈店铺核实", "")));

        Map<String, Object> data = controller.aiReplySuggestion(7003L).getData();

        assertTrue((Boolean) data.get("ok"));
        assertEquals("感谢认可，物流问题已反馈店铺核实", data.get("suggestedReply"));
        assertEquals(7003L, ((Number) data.get("commentId")).longValue());
    }

    @Test
    @DisplayName("对面回 ok=false + reason ⇒ 原样递回（前端如实显示，⛔ 后台不换成客气话）")
    void rejectionReasonSurvivesTheHop() {
        when(client.replySuggestion(7004L))
                .thenReturn(CommonResult.success(payload(false, "", "forbidden-promise:退款")));

        Map<String, Object> data = controller.aiReplySuggestion(7004L).getData();

        assertFalse((Boolean) data.get("ok"));
        assertEquals("forbidden-promise:退款", data.get("reason"));
        assertEquals("", data.get("suggestedReply"));

        ArgumentCaptor<Long> id = ArgumentCaptor.forClass(Long.class);
        verify(client).replySuggestion(id.capture());
        assertEquals(7004L, id.getValue().longValue());
    }
}
