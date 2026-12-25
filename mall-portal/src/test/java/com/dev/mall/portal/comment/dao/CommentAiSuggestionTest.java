package com.dev.mall.portal.comment.dao;

import com.dev.mall.portal.comment.service.CommentAiService;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.comment.dao.PortalCommentAiDao;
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
 * 商品评价的 AI 回复建议（{@code POST /internal/comment-ai/reply-suggestion/{id}}）服务侧行为。
 *
 * <p>该调用是同步的，且每次都会消耗一次模型生成费用，因此前四条用例验证「什么情况下一次模型请求都不该发出」：
 * 功能未配置、或评价没有正文时，直接返回原因（reason），而不是先发出请求再等它失败。
 *
 * <p>后三条验证 mall-ai 返回响应之后的映射行为：用 JDK 内置 {@link HttpServer} 起真实桩服务——
 * 「失败时 text 必须为空」这条规则落在响应映射上，前四条走的早退分支覆盖不到它。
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
        // 对照：base-url 指向必然连不上的环回端口，若真的发出了请求，reason 会是异常类名而不是 no-content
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
     * 下面三条覆盖 {@code suggestReply} 的最后一段逻辑：把 mall-ai 的响应翻成 {@code SuggestionOutcome}。
     * 前四条都走「请求未发出」的早退分支，这段映射若写错（比如把对面的 text 无条件透传），
     * 前四条一条也抓不到，所以用 JDK 内置 {@link HttpServer} 起桩服务固定对面返回的形状。
     */
    @Test
    @DisplayName("对面回 ok=false 却带着半截文本 ⇒ 收成空文本（守卫：不合规的草稿不许递给运营）")
    void rejectedDraftIsStrippedToEmptyText() throws IOException {
        stubMallAi(200, "{\"code\":200,\"data\":{\"ok\":false,\"suggestedReply\":\"感谢您的反馈，我们给您退款\","
                + "\"reason\":\"forbidden-promise:退款\"}}");
        CommentAiService service = new CommentAiService(daoWithContent(), baseUrl(), "tok", 300, 800, 1);

        CommentAiService.SuggestionOutcome got = service.suggestReply(7001L);

        assertThat(got.ok()).isFalse();
        // 关键断言：ok=false 已被守卫判为不可用，带承诺的文案不允许透传给运营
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
