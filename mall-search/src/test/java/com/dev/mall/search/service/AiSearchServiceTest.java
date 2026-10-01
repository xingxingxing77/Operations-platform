package com.dev.mall.search.service;

import com.dev.mall.search.domain.AiSearchResult;
import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code /aiSearch} 的降级契约单测（判据⑤-5 的离线半边）。
 *
 * <p>上游用一个真 HTTP 服务（{@code com.sun.net.httpserver}，端口 0 随机）而不是 mock —— 要证的是
 * 「请求真发对了、票真进了头、响应真按形状解析」，mock 掉客户端这几条一条都证不了。
 *
 * <p>🔴 每个「回落」判据都配了**阳性对照**：既断 {@code fallback=true}，也断本机 BM25 真被调用且
 * 结果进了 {@code list}；第 1 条与第 6 条还反着断「上游一次都没被请求 / BM25 一次都没被碰」
 * —— 否则「回落了」与「压根没走这条路」读出来一模一样（本仓栽过这个形状）。
 */
class AiSearchServiceTest {

    private final EsProductService esProductService = mock(EsProductService.class);

    private HttpServer upstream;
    private String baseUrl;

    private final AtomicInteger upstreamCalls = new AtomicInteger();
    private final List<String> seenTickets = Collections.synchronizedList(new ArrayList<>());
    private final List<String> seenBodies = Collections.synchronizedList(new ArrayList<>());

    private volatile int upstreamStatus = 200;
    private volatile String upstreamBody = "";

    @BeforeEach
    void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/retrieval/search", this::handle);
        upstream.start();
        baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
        // 回落的落点：默认给一页 BM25 结果，各判据按需覆写
        // 回落走的是 8 参重载（sort=0、无 filter）—— 与 GET /esProduct/search 同一条查询构造器
        when(esProductService.search(anyString(), any(), any(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenReturn(page(product(45L, "小米蓝牙耳机"), product(30L, "T恤")));
    }

    @AfterEach
    void stopUpstream() {
        upstream.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        upstreamCalls.incrementAndGet();
        seenTickets.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-AI-Ticket")));
        try (InputStream in = exchange.getRequestBody()) {
            seenBodies.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        byte[] out = upstreamBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.getResponseHeaders().add("X-Trace-Id", "trace-from-upstream");
        exchange.sendResponseHeaders(upstreamStatus, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private AiSearchService service() {
        return new AiSearchService(esProductService, baseUrl, 500, 3000);
    }

    // ===== 1. 没票：回落，且**一次上游请求都不发** =====
    @Test
    @DisplayName("没带 X-AI-Ticket ⇒ 回落 BM25，且不发上游请求（省一次必然 401 的 RTT）")
    void missingTicketFallsBackWithoutCallingUpstream() {
        AiSearchResult result = service().search("耳机", "product", "   ", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("ticket-missing");
        assertThat(upstreamCalls.get()).as("没票就不该发请求").isZero();
        assertThat(result.getList()).as("阳性对照：BM25 那页真被取回来了").hasSize(2);
        assertThat(result.getHits()).isEmpty();
    }

    // ===== 2. 上游连不上 =====
    @Test
    @DisplayName("mall-ai 端口没人听 ⇒ 回落 BM25（reason=upstream-unreachable），HTTP 层不抛")
    void unreachableUpstreamFallsBack() throws IOException {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        AiSearchService service = new AiSearchService(esProductService,
                "http://127.0.0.1:" + deadPort, 300, 300);

        AiSearchResult result = service.search("耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("upstream-unreachable");
        assertThat(result.getList()).hasSize(2);
    }

    // ===== 3. 上游自己降级：理由原样透传 =====
    @Test
    @DisplayName("mall-ai 回 200+fallback=true ⇒ 本机也回落，且 reason 带上游原文（不改写）")
    void upstreamFallbackIsPropagatedVerbatim() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"fallback\":true,\"hits\":[],\"reason\":\"search-unavailable\"}}";

        AiSearchResult result = service().search("耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("upstream:search-unavailable");
        assertThat(result.getTraceId()).as("traceId 透传，便于对账").isEqualTo("trace-from-upstream");
        assertThat(result.getList()).hasSize(2);
        assertThat(upstreamCalls.get()).isEqualTo(1);
    }

    // ===== 4. 上游 401/403/5xx：都不许把搜索页打成错误页 =====
    @Test
    @DisplayName("上游回 401 ⇒ 回落 BM25，且 reason 带状态码（票过期不该让搜索失败）")
    void upstream401FallsBackWithStatusInReason() {
        upstreamStatus = 401;
        upstreamBody = "{\"code\":401,\"message\":\"票无效\",\"data\":null}";

        AiSearchResult result = service().search("耳机", "product", "expired-ticket", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("upstream-http-401");
        assertThat(result.getList()).hasSize(2);
    }

    // ===== 5. AI 路径：请求真发对了 + 顺序来自命中 + insight 不编 =====
    @Test
    @DisplayName("AI 路径：票进头、body 是 {query,corpus}、list 按命中顺序展开、insight 保持 null")
    void aiPathSendsTicketAndKeepsHitOrder() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"corpus\":\"product\",\"cacheHit\":false,"
                + "\"topK\":5,\"rrfK\":60,\"numCandidates\":50,"
                + "\"hits\":[{\"id\":45,\"score\":0.9},{\"id\":30,\"score\":0.5}]}}";
        // 故意乱序返回，证明 list 的顺序来自 hits 而不是这次查询
        when(esProductService.highlightByIds(any(), any())).thenReturn(List.of(
                vo(30L, "T恤", null), vo(45L, "小米蓝牙耳机", "<em>小米</em>蓝牙耳机")));

        AiSearchResult result = service().search("500 以内的耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).as("AI 路径成功 ⇒ fallback 必须为 false").isFalse();
        assertThat(result.getReason()).isNull();
        assertThat(result.getHits()).extracting("id").containsExactly(45L, 30L);
        assertThat(result.getList()).extracting("id").as("list 顺序 = 命中顺序").containsExactly(45L, 30L);
        assertThat(result.getList()).extracting("highlightName").as("批72-补：AI 路径也要带高亮（与 /esProduct/search 同构）")
                .containsExactly("<em>小米</em>蓝牙耳机", null);
        assertThat(result.getList()).extracting("name").as("高亮为空时前端回退用 name ⇒ 裸 name 必须还在")
                .containsExactly("小米蓝牙耳机", "T恤");
        assertThat(result.getTotal()).isEqualTo(2);
        // 🔴 insight 不在这里：FA3 把它做成了**独立端点**（mall-ai `POST /retrieval/insight`），
        //    本口不含该字段（留一个恒 null 的字段会被误读成「这里支持洞察」）⇒ 断言随之删除。
        // 阳性对照：请求真发出去了，且票与检索式逐字对
        assertThat(upstreamCalls.get()).isEqualTo(1);
        assertThat(seenTickets).containsExactly("ticket-abc");
        assertThat(seenBodies.get(0)).contains("\"query\":\"500 以内的耳机\"").contains("\"corpus\":\"product\"");
    }

    // ===== 6. 非商品面：诚实返回空，⛔ 不许拿商品顶 =====
    @Test
    @DisplayName("corpus=faq 且无票 ⇒ 空结果 + reason 标 no-local-fallback-for-corpus，且一次都不碰 BM25")
    void nonProductCorpusHasNoLocalFallbackAndDoesNotTouchBm25() {
        AiSearchResult result = service().search("怎么退货", "faq", null, 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("ticket-missing;no-local-fallback-for-corpus");
        assertThat(result.getList()).as("⛔ 不许拿商品列表冒充 FAQ 答案").isEmpty();
        assertThat(result.getTotal()).isZero();
        verify(esProductService, never()).search(anyString(), any(), any(), anyInt(), anyInt(), anyInt(), any(), any());
    }

    // ===== 7. 命中里有的 id 在 pms 里查不到（向量索引比 pms 新） =====
    @Test
    @DisplayName("命中的 id 在 pms 里查不到 ⇒ 跳过该条而不是给 null（下架未对齐的症状要能被看见）")
    void missingHitInPmsIsSkipped() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"hits\":[{\"id\":45,\"score\":0.9},{\"id\":999,\"score\":0.1}]}}";
        when(esProductService.highlightByIds(any(), any())).thenReturn(List.of(vo(45L, "小米蓝牙耳机", null)));

        AiSearchResult result = service().search("耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).isFalse();
        assertThat(result.getList()).extracting("id").containsExactly(45L);
        assertThat(result.getHits()).as("hits 是上游原文，照旧两条").hasSize(2);
    }

    // ===== 7b. 高亮只在 name 上与搜索口同构（批72-补） =====
    @Test
    @DisplayName("高亮由 EsProductService 给（⛔ 不在 Java 侧拿 query 拼）⇒ 检索式原样传给了它")
    void highlightQueryIsHandedToTheSearchServiceVerbatim() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"hits\":[{\"id\":45,\"score\":0.9}]}}";
        when(esProductService.highlightByIds(any(), any())).thenReturn(List.of(vo(45L, "小米蓝牙耳机", null)));

        service().search("小米 蓝牙", "product", "ticket-abc", 1, 10);

        verify(esProductService).highlightByIds(eq(List.of(45L)), eq("小米 蓝牙"));
    }

    // ===== 8. 未配 base-url：能力未开，不是故障 =====
    @Test
    @DisplayName("mall.ai.base-url 为空 ⇒ 恒回落（reason=not-configured），不尝试发请求")
    void notConfiguredFallsBack() {
        AiSearchService service = new AiSearchService(esProductService, "", 500, 3000);

        AiSearchResult result = service.search("耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("not-configured");
        assertThat(result.getList()).hasSize(2);
        assertThat(upstreamCalls.get()).isZero();
    }

    // ===== 9. 上游返回的不是 JSON：仍不许抛 =====
    @Test
    @DisplayName("上游回一段非 JSON ⇒ 回落 BM25（形状不认识也算不可用）")
    void nonJsonUpstreamBodyFallsBack() {
        upstreamBody = "<html>502 Bad Gateway</html>";

        AiSearchResult result = service().search("耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("upstream-unreachable");
        assertThat(result.getList()).hasSize(2);
    }

    // ===== 10. 分页参数：1 基进、0 基给服务层、原样回显 =====
    @Test
    @DisplayName("pageNum/pageSize：对外 1 基，进 ES 服务层减 1（现证的服务层是 0 基）")
    void paginationIsOneBasedForCallersAndZeroBasedDownstream() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"fallback\":true,\"reason\":\"not-configured\",\"hits\":[]}}";

        AiSearchResult result = service().search("耳机", "product", "ticket-abc", 3, 7);

        assertThat(result.getPageNum()).as("回显给调用方的仍是它给的 1 基页码").isEqualTo(3);
        assertThat(result.getPageSize()).isEqualTo(7);
        verify(esProductService).search(eq("耳机"), isNull(), isNull(), eq(2), eq(7), eq(0), isNull(), isNull());
    }

    // ===== 10b. 首页：1 ⇒ 0（这条是上面那个换算的边界） =====
    @Test
    @DisplayName("pageNum=1 落到服务层的第 0 页，且走的是与 /esProduct/search 同一条 8 参重载")
    void firstPageMapsToZero() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"fallback\":true,\"reason\":\"not-configured\",\"hits\":[]}}";

        AiSearchResult result = service().search("小米", "product", null, 1, 10);

        assertThat(result.getList()).as("阳性对照：首页必须真有内容").hasSize(2);
        verify(esProductService).search(eq("小米"), isNull(), isNull(), eq(0), eq(10), eq(0), isNull(), isNull());
        // 🔴 反向钉死：3 参重载是派生查询（朴素 bool/should），与 C 端搜索页的 function_score 算分不同
        // ⇒ 用它会让降级后的列表顺序与正常搜索不一样（2026-09-29 实测，见 AiSearchService 的 javadoc）
        verify(esProductService, never()).search(anyString(), anyInt(), anyInt());
    }

    // ===== 11. 200 但形状不认识：必须是回落，不能是「AI 路径 + 0 条」 =====
    @Test
    @DisplayName("上游回 200 但没有 fallback 位也没有 hits 数组 ⇒ 回落（否则搜索页显示空结果，像结论）")
    void unrecognizedShapeFallsBackInsteadOfReturningZeroHits() {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"whatever\":1}}";

        AiSearchResult result = service().search("耳机", "product", "ticket-abc", 1, 10);

        assertThat(result.isFallback()).isTrue();
        assertThat(result.getReason()).isEqualTo("upstream-bad-shape");
        assertThat(result.getList()).as("阳性对照：BM25 那页真被取回来了").hasSize(2);
    }

    // ===== 12. 契约层：**序列化之后** list[] 里真的有 highlightName =====
    //
    // 🔴 为什么单独钉这两条：「Java 对象上有这个字段」≠「HTTP 响应里有这个字段」。
    //    `AiSearchResult.list` 声明的是 `List<EsProduct>`，高亮在子类 `EsProductVO` 上 ——
    //    只有 Jackson 按**运行期类型**序列化，前端才拿得到。前端 `mall-app-web/src/pages/product/list.vue:74`
    //    是 `v-if="item.highlightName"`，拿不到就静默回退成 `name`（页面照常、高亮消失 = 最像"没事"的失败）。
    @Test
    @DisplayName("契约层：AI 路径序列化后 list[] 带 highlightName（声明的是 List<EsProduct>，靠运行期类型带出去）")
    void serializedAiListCarriesHighlightName() throws Exception {
        upstreamBody = "{\"code\":200,\"message\":\"success\",\"data\":{\"hits\":[{\"id\":45,\"score\":0.9}]}}";
        when(esProductService.highlightByIds(any(), any()))
                .thenReturn(List.of(vo(45L, "小米蓝牙耳机", "<em>小米</em>蓝牙耳机")));

        AiSearchResult result = service().search("小米", "product", "ticket-abc", 1, 10);
        String json = new ObjectMapper().writeValueAsString(result);

        assertThat(json).as("list[] 的元素必须把 highlightName 带进 JSON，否则前端只能回退用 name")
                .contains("\"highlightName\":\"<em>小米</em>蓝牙耳机\"");
        assertThat(json).as("阳性对照：同一条的裸 name 也在 ⇒ 这段 JSON 确实是那条商品，不是空壳")
                .contains("\"name\":\"小米蓝牙耳机\"");
    }

    @Test
    @DisplayName("契约层：回落路径的 list[] 同样带 highlightName（前端那条「回落不带高亮」的注释已过期）")
    void serializedFallbackListCarriesHighlightName() throws Exception {
        when(esProductService.search(anyString(), any(), any(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenReturn(page(vo(45L, "小米蓝牙耳机", "<em>小米</em>蓝牙耳机")));

        AiSearchResult result = service().search("小米", "product", null, 1, 10);   // 没票 ⇒ 回落

        assertThat(result.isFallback()).isTrue();
        assertThat(new ObjectMapper().writeValueAsString(result))
                .as("回落那条走的是 Page<EsProduct>（里面装的也是 VO）⇒ 同样要带出去")
                .contains("\"highlightName\":\"<em>小米</em>蓝牙耳机\"");
    }

    private static Page<EsProduct> page(EsProduct... products) {
        return new PageImpl<>(List.of(products));
    }

    private static EsProduct product(Long id, String name) {
        EsProduct product = new EsProduct();
        product.setId(id);
        product.setName(name);
        return product;
    }

    /** AI 路径展开出来的是 VO（多一个 highlightName）—— 夹具按真类型造，别用 EsProduct 顶。 */
    private static EsProductVO vo(Long id, String name, String highlightName) {
        EsProductVO product = new EsProductVO();
        product.setId(id);
        product.setName(name);
        product.setHighlightName(highlightName);
        return product;
    }
}
