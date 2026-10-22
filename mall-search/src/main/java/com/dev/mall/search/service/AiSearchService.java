package com.dev.mall.search.service;

import com.dev.mall.search.domain.AiHit;
import com.dev.mall.search.domain.AiSearchResult;
import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.domain.EsProductVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * AI 检索在 mall-search 这一侧的薄壳：转发给 mall-ai，任何失败就地回落本机 BM25。
 *
 * <p>三条固定契约：
 * <ol>
 *   <li><b>永不 5xx</b>：票没带、mall-ai 连不上、mall-ai 自己降级、上游回 4xx/5xx、响应形状不认识
 *       —— 五种情况都收敛成"本机 BM25 + {@code fallback=true} + {@code X-AI-Fallback: true}"；
 *   <li><b>票只透传，不验</b>：{@code X-AI-Ticket} 由调用方带来（会员从 {@code POST
 *       /mall-portal/member/ai/ticket} 换取），本服务既不签发也不解析——鉴权只由 mall-ai 做（scope 判定）；
 *   <li><b>{@code insight} 不在这里编</b>：恒为 {@code null}。"证据不足就不生成"——
 *       宁可留空字段，也不拿 BM25 的首条商品标题冒充 AI 结论。
 * </ol>
 *
 * <p>本类不引入生成（generation）能力：这里只发一次 HTTP，调 mall-ai 的 {@code /retrieval/search}，
 * 该链路本身不含任何 LLM 生成步骤。
 */
@Service
public class AiSearchService {

    /** 回落标记头，与 mall-ai 侧同名同义，前端据此统一识别降级结果。 */
    public static final String FALLBACK_HEADER = "X-AI-Fallback";
    /** 上游 traceId 透传头。 */
    public static final String TRACE_HEADER = "X-Trace-Id";

    /** 商品语料面。其余面（faq/comment）本机没有对应索引，无法回落，见 {@link #localFallback}。 */
    public static final String CORPUS_PRODUCT = "product";

    private static final Logger LOGGER = LoggerFactory.getLogger(AiSearchService.class);

    private final EsProductService esProductService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 配了 base-url 才会创建该客户端；未配置表示"AI 检索能力未开启"，请求恒回落（不是故障）。 */
    private final RestClient restClient;

    public AiSearchService(EsProductService esProductService,
                           @Value("${mall.ai.base-url:}") String baseUrl,
                           @Value("${mall.ai.search.connect-timeout-ms:500}") int connectTimeoutMs,
                           @Value("${mall.ai.search.read-timeout-ms:3000}") int readTimeoutMs) {
        this.esProductService = esProductService;
        if (baseUrl == null || baseUrl.isBlank()) {
            this.restClient = null;
            LOGGER.warn("未配 mall.ai.base-url ⇒ /aiSearch 恒回落 BM25（能力未开，不是故障）");
        } else {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(connectTimeoutMs);
            factory.setReadTimeout(readTimeoutMs);
            this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
            LOGGER.info("AI 检索口就绪 base_url={} connect_timeout={}ms read_timeout={}ms",
                    baseUrl, connectTimeoutMs, readTimeoutMs);
        }
    }

    /**
     * 一次 AI 检索。任何失败都不抛出——见类注释第 1 条。
     *
     * @param ticket 调用方带来的 {@code X-AI-Ticket}，可为空（为空则直接回落，且不向上游发请求）
     */
    public AiSearchResult search(String query, String corpus, String ticket, int pageNum, int pageSize) {
        String face = (corpus == null || corpus.isBlank()) ? CORPUS_PRODUCT : corpus.trim();
        if (restClient == null) {
            return localFallback(query, face, pageNum, pageSize, "not-configured");
        }
        if (ticket == null || ticket.isBlank()) {
            // 没票就不发请求：mall-ai 那一跳必然 401，白花一次 RTT 还污染它的审计日志
            return localFallback(query, face, pageNum, pageSize, "ticket-missing");
        }

        String traceId = null;
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("query", query);
            payload.put("corpus", face);
            ResponseEntity<String> response = restClient.post()
                    .uri("/retrieval/search")
                    .header("X-AI-Ticket", ticket)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .toEntity(String.class);
            traceId = response.getHeaders().getFirst(TRACE_HEADER);

            JsonNode data = objectMapper.readTree(response.getBody() == null ? "{}" : response.getBody()).path("data");
            if (data.path("fallback").asBoolean(false)) {
                // 上游自己降级（断 ES / 断 embedding / 未配能力）：理由原样透传，别改写成我这一层的话术
                String upstream = data.path("reason").asText("unspecified");
                LOGGER.warn("trace_id={} AI 检索上游降级 reason={} ⇒ 本机回落 BM25", traceId, upstream);
                return localFallback(query, face, pageNum, pageSize, "upstream:" + upstream, traceId);
            }
            List<AiHit> hits = parseHits(data.path("hits"));
            if (!data.path("hits").isArray()) {
                // HTTP 200 但响应形状不认识（没有 fallback 位、也没有 hits 数组）：当作不可用，回落。
                // 若按"AI 路径 + 0 条"返回，搜索页会显示空结果——看着像没有匹配，其实是没接上。
                LOGGER.warn("trace_id={} AI 检索响应形状不认识（无 fallback 无 hits）⇒ 本机回落 BM25", traceId);
                return localFallback(query, face, pageNum, pageSize, "upstream-bad-shape", traceId);
            }
            LOGGER.info("trace_id={} AI 检索命中 corpus={} hits={} rrfK={} numCandidates={}",
                    traceId, face, hits.size(), data.path("rrfK").asInt(0), data.path("numCandidates").asInt(0));
            return aiResult(face, hits, query, traceId, pageNum, pageSize);
        } catch (RestClientResponseException e) {
            // 4xx/5xx 都收进来：401/403 是票的问题、422 是长度、5xx 是它自己坏了 —— 都不该让搜索页失败
            LOGGER.warn("trace_id={} AI 检索上游回 HTTP {} ⇒ 本机回落 BM25", traceId, e.getStatusCode().value());
            return localFallback(query, face, pageNum, pageSize, "upstream-http-" + e.getStatusCode().value(), traceId);
        } catch (Exception e) {
            // 连不上 / 超时 / 响应不是 JSON：同时记最外层异常类名、根因类名与一行消息。
            // 只记最外层类名（RestClientException）分不清"连不上""读超时""连接被重置"，
            // 等于把一次真实的降级变成不可诊断。消息里可能带 URL/端口但不含凭据，照记（截 200 字）。
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            LOGGER.warn("trace_id={} AI 检索上游不可用（{}/{}: {}）⇒ 本机回落 BM25", traceId,
                    e.getClass().getSimpleName(), root.getClass().getSimpleName(),
                    String.valueOf(root.getMessage()).substring(0, Math.min(200, String.valueOf(root.getMessage()).length())));
            return localFallback(query, face, pageNum, pageSize, "upstream-unreachable", traceId);
        }
    }

    private AiSearchResult aiResult(String face, List<AiHit> hits, String query, String traceId,
                                    int pageNum, int pageSize) {
        AiSearchResult result = new AiSearchResult();
        result.setFallback(false);
        result.setCorpus(face);
        result.setTraceId(traceId);
        result.setHits(hits);
        result.setTotal(hits.size());
        result.setPageNum(pageNum);
        result.setPageSize(pageSize);
        result.setList(CORPUS_PRODUCT.equals(face) ? expandProducts(hits, query, traceId) : List.of());
        return result;
    }

    /**
     * 按命中顺序展开商品。库里查不到的命中跳过并告警——那是"向量索引比商品表新"的症状（下架未对齐）。
     *
     * <p>展开时带上与 {@code /esProduct/search} 同构的 {@code highlightName}：若只用 {@code findById}
     * 取裸文档，同一个搜索页会出现"匿名走 BM25 有高亮、带票走 AI 路径没高亮"的不一致，取决于走哪条路。
     * 高亮由 {@code EsProductService#highlightByIds} 用同一段 ES 构造给出，
     * 不在 Java 侧拿 query 对 name 做字符串替换——那会与真实高亮（IK 分词）不一致。
     *
     * <p>顺序仍以命中顺序为准（ES 不保证按入参顺序返回）。
     */
    private List<EsProduct> expandProducts(List<AiHit> hits, String query, String traceId) {
        List<Long> ids = hits.stream().map(AiHit::getId).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, EsProduct> byId = new HashMap<>();
        for (EsProductVO vo : esProductService.highlightByIds(ids, query)) {
            if (vo != null && vo.getId() != null) {
                byId.put(vo.getId(), vo);
            }
        }
        List<EsProduct> ordered = new ArrayList<>(ids.size());
        List<Long> missing = new ArrayList<>();
        for (Long id : ids) {
            EsProduct product = byId.get(id);
            if (product == null) {
                missing.add(id);
            } else {
                ordered.add(product);
            }
        }
        if (!missing.isEmpty()) {
            LOGGER.warn("trace_id={} {} 发命中在 pms 里查不到（向量索引比 pms 新？）ids={}", traceId, missing.size(), missing);
        }
        return ordered;
    }

    private List<AiHit> parseHits(JsonNode hits) {
        List<AiHit> parsed = new ArrayList<>();
        if (hits == null || !hits.isArray()) {
            return parsed;
        }
        for (JsonNode hit : hits) {
            JsonNode id = hit.path("id");
            if (id.isMissingNode() || id.isNull()) {
                continue;
            }
            parsed.add(new AiHit(id.asLong(), hit.path("score").asDouble(0d)));
        }
        return parsed;
    }

    private AiSearchResult localFallback(String query, String face, int pageNum, int pageSize, String reason) {
        return localFallback(query, face, pageNum, pageSize, reason, null);
    }

    /**
     * 落回本机 BM25。
     *
     * <p><b>pageNum 按 1 基接收，进服务层减 1</b>：{@code EsProductServiceImpl#search} 把 pageNum
     * 直接喂给 {@code PageRequest.of(pageNum, …)}（0 基），而 {@code RequestParamGuardInterceptor}
     * 又拒绝显式传 0（"pageNum 必须从 1 开始"），所以在 HTTP 面上 0 基首页只能靠"不传"表达。
     * 本方法按调用方直觉收 1 基（与前端页码状态一致），换算收在这一个点；
     * 注意与 {@code GET /esProduct/search} 的页码语义不同。
     *
     * <p><b>必须调 8 参重载（{@code sort=0}、无 filter），不能调 3 参那个</b>：
     * 3 参重载走派生查询 {@code findByNameOrSubTitleOrKeywords}（朴素 bool/should），而 C 端搜索页走的
     * {@code GET /esProduct/search} 是 8 参重载的 <b>function_score（name×10 / subTitle×5 / keywords×2、minScore 2.0）</b>。
     * 两条查询算分方式不同，同一关键词的排序结果也不同（各自稳定，但互不相等）。
     * 降级的意义是"退回用户本来会看到的那份结果"，所以回落必须与正常搜索共用同一条查询构造。
     */
    private AiSearchResult localFallback(String query, String face, int pageNum, int pageSize,
                                         String reason, String traceId) {
        AiSearchResult result = new AiSearchResult();
        result.setFallback(true);
        result.setCorpus(face);
        result.setTraceId(traceId);
        result.setHits(List.of());
        result.setPageNum(pageNum);
        result.setPageSize(pageSize);
        if (!CORPUS_PRODUCT.equals(face)) {
            // 本机只有 pms 这一份索引，非商品面没有可回落的内容。返回空列表是诚实结果：
            // 拿商品去顶 faq 的问题，等于给调用方一个看着像答案的错误结果
            result.setReason(reason + ";no-local-fallback-for-corpus");
            result.setList(List.of());
            result.setTotal(0);
            LOGGER.warn("corpus={} 无本机回落物 ⇒ 空结果 + fallback=true（reason={}）", face, result.getReason());
            return result;
        }
        Page<EsProduct> page = esProductService.search(query, null, null, Math.max(pageNum - 1, 0), pageSize, 0, null, null);
        result.setReason(reason);
        result.setList(page.getContent());
        result.setTotal(page.getTotalElements());
        LOGGER.info("回落 BM25 query_len={} pageNum={} pageSize={} total={} reason={}",
                query == null ? 0 : query.length(), pageNum, pageSize, page.getTotalElements(), reason);
        return result;
    }
}
