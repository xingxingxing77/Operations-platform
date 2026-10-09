package com.dev.mall.portal.service;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.dao.PortalCommentAiDao;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批259 · 回复建议口（{@code POST /internal/comment-ai/reply-suggestion/{id}}）服务侧的口径。
 *
 * <p>这一格的特殊性：它是**同步、点一下花一次钱**的，所以前四条钉的是<b>什么情况下一次模型都不该打</b>：
 * 功能没开、或这条评价压根没有正文 ⇒ 直接回 reason，⛔ 不许先把请求发出去再等失败。
 *
 * <p>后三条（同一批补的）钉的是<b>对面给了形状之后</b>那一格：真桩口起 JDK {@link HttpServer}，
 * 因为"失败时 text 必须是空"这条纪律落在**响应映射**上，前四条走的是早退分支，一条也抓不到它。
 */
class CommentAiSuggestionTest {

    private static final String UNREACHABLE = "http://127.0.0.1:1";

    private static PmsComment comment(String content) {
        PmsComment c = new PmsComment();
        c.setId(7001L);
        c.setProductId(27L);
        c.setProductName("小米耳机");
        c.setContent(content);
        c.setStar(5);
        return c;
    }

    @Test
    @DisplayName("没配 base-url ⇒ disabled，且 DAO 一次都不碰（功能未开不等于会去查库）")
    void disabledWhenNotConfigured() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        CommentAiService service = new CommentAiService(dao, "", "", 1, 1, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).isFalse();
        assertThat(got.reason()).isEqualTo("disabled");
        assertThat(got.text()).isEmpty();
        Mockito.verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("取不到正文（行不存在 / 正文空白）⇒ no-content，⛔ 一次模型都不打")
    void nothingToDraftNeverSpendsAGeneration() {
        PortalCommentAiDao missing = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(missing.selectForAnalysis(7001L)).thenReturn(null);
        CommentAiService service = new CommentAiService(missing, UNREACHABLE, "tok", 500, 1000, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).isFalse();
        assertThat(got.reason()).isEqualTo("no-content");

        PortalCommentAiDao blank = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(blank.selectForAnalysis(7002L)).thenReturn(comment("   "));
        CommentAiService service2 = new CommentAiService(blank, UNREACHABLE, "tok", 500, 1000, 1);

        assertThat(service2.suggestReply(7002L).reason()).isEqualTo("no-content");
        // 阳性对照：base-url 是必然连不上的环回端口 ⇒ 若真发了请求，reason 会是异常类名而不是 no-content
        Mockito.verify(blank).selectForAnalysis(7002L);
    }

    @Test
    @DisplayName("通道断 ⇒ 回异常类型名（可对账），且 text 必须为空 —— ⛔ 半截话不许递给运营复制")
    void transportFailureYieldsEmptyText() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("物流太慢了"));
        CommentAiService service = new CommentAiService(dao, UNREACHABLE, "tok", 300, 800, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).isFalse();
        assertThat(got.text()).as("失败那一档不许夹任何占位文本").isEmpty();
        assertThat(got.reason()).as("reason 要能说出是哪一类失败（连接被拒 vs 超时）").isNotBlank();
    }

    /**
     * 🔴 下面三条打的是 `suggestReply` 的**最后一格**（把 mall-ai 的响应翻成 `SuggestionOutcome`）。
     * 上面四条都走的是"压根没发出去"那几档 ⇒ 这一格若写错（比如把对面的 text 无条件透传），
     * 前四条一条都抓不到 —— 所以这里用 JDK 内置 {@link HttpServer} 起桩口把**对面给的形状**钉住。
     */
    @Test
    @DisplayName("对面回 ok=false 却带着半截文本 ⇒ 收成空文本（守卫：不合规的草稿不许递给运营）")
    void rejectedDraftIsStrippedToEmptyText() throws IOException {
        stubMallAi(200, "{\"code\":200,\"data\":{\"ok\":false,\"suggestedReply\":\"感谢您的反馈，我们给您退款\","
                + "\"reason\":\"forbidden-promise:退款\"}}");
        CommentAiService service = new CommentAiService(daoWithContent(), baseUrl(), "tok", 300, 800, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).isFalse();
        // 这条是本轮的主判据：对面的 ok=false 已被守卫判死，⛔ 那句带承诺的话不许穿过 portal
        assertThat(got.text()).as("没起草成的文本必须整条丢掉").isEmpty();
        assertThat(got.reason()).isEqualTo("forbidden-promise:退款");
    }

    @Test
    @DisplayName("阳性对照：对面回 ok=true ⇒ 文本逐字透传，且内部凭据真的带上了")
    void acceptedDraftPassesThroughVerbatim() throws IOException {
        stubMallAi(200, "{\"code\":200,\"data\":{\"ok\":true,\"suggestedReply\":\"感谢认可，物流问题已反馈店铺核实\","
                + "\"reason\":\"\"}}");
        CommentAiService service = new CommentAiService(daoWithContent(), baseUrl(), "tok", 300, 800, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).isTrue();
        assertThat(got.text()).isEqualTo("感谢认可，物流问题已反馈店铺核实");
        assertThat(capturedToken.get()).as("Feign/RestClient 这一跳必须带内部凭据（口在 /internal/** 下）")
                .isEqualTo("tok");
    }

    @Test
    @DisplayName("对面回 ok=true 但文本是空白 ⇒ 仍判不可用（成功位与内容必须同时成立）")
    void blankTextUnderOkTrueIsStillRejected() throws IOException {
        stubMallAi(200, "{\"code\":200,\"data\":{\"ok\":true,\"suggestedReply\":\"   \",\"reason\":\"\"}}");
        CommentAiService service = new CommentAiService(daoWithContent(), baseUrl(), "tok", 300, 800, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).as("ok=true + 空文本 = 没有可复制的东西，不许当成功").isFalse();
        assertThat(got.text()).isEmpty();
    }

    private PortalCommentAiDao daoWithContent() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("物流太慢了，客服也不理人"));
        return dao;
    }

    private final AtomicReference<String> capturedToken = new AtomicReference<>();

    private HttpServer server;

    private void stubMallAi(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/analysis/reply-suggestion", exchange -> {
            capturedToken.set(exchange.getRequestHeaders().getFirst("X-Mall-Internal-Token"));
            exchange.getRequestBody().readAllBytes();
            byte[] resp = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }
}
