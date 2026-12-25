package com.dev.mall.portal.comment.service;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.portal.comment.dao.PortalCommentAiDao;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评价摘要的 portal 侧透传服务（C 端商详页「评价摘要」的数据源）。
 *
 * <p>读取本服务的聚合查询（{@link PortalCommentAiDao#selectAspectRowsForSummary}）+ 已分析条数 + 商品名，
 * 组装成 mall-ai {@code POST /analysis/summary} 认得的请求体送过去。摘要生成的门槛（最少分析条数）
 * 与缓存（TTL、进程内）都在 mall-ai 侧 —— portal 只透传，不自己另算一套门槛、
 * 也不引入第二份缓存（两份缓存必然漂移）。摘要生成调用真实模型，属于付费路径：
 * 本服务不做任何写操作，任何失败都降级成 {@code {reason: …}} 形状（不打断商详页主流程）。
 *
 * <p>脱敏边界：送出去的只有聚合后的维度计数、已分析条数与商品名，
 * 不送任何评价原文/昵称/手机号 —— mall-ai 侧是结构性脱敏（{@code SummaryBody} 多塞的键一律丢弃），
 * 这侧的纪律是根本不塞。
 *
 * <p>刻意不挂在 {@link CommentAiService} 上：那几个手搓构造的测试夹具不为第二个用途扩构造参数；
 * {@code mall.ai.base-url} 未配置时功能视为未开启，返回 {@code {reason: summary-disabled}} 形状。
 */
@Service
public class CommentAiSummaryService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CommentAiSummaryService.class);
    /** mall-ai {@code SummaryBody.aspects} 的 max_length；SQL 侧已 LIMIT，这里再做一层防御（两层独立生效，测试可分别覆盖）。 */
    static final int MAX_ASPECT_ROWS = 50;

    private final PortalCommentAiDao commentAiDao;
    private final PmsProductMapper productMapper;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String internalToken;

    public CommentAiSummaryService(PortalCommentAiDao commentAiDao,
                                   PmsProductMapper productMapper,
                                   ObjectMapper objectMapper,
                                   @Value("${mall.ai.base-url:}") String baseUrl,
                                   @Value("${mall.internal.token:}") String internalToken) {
        this.commentAiDao = commentAiDao;
        this.productMapper = productMapper;
        this.objectMapper = objectMapper;
        this.internalToken = internalToken;
        if (baseUrl == null || baseUrl.isBlank()) {
            this.restClient = null;
            LOGGER.warn("未配 mall.ai.base-url ⇒ 评价摘要功能未开（回 summary-disabled 形状，商详页照常出评价列表）");
        } else {
            var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(500);
            // mall-ai 侧摘要单次等待默认 8s（summary_max_tokens=800 的思考型模型）；读超时给一倍余量
            factory.setReadTimeout(15_000);
            this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
            LOGGER.info("评价摘要透传就绪：baseUrl={}（读超时 15s）", baseUrl);
        }
    }

    /**
     * C 端返回形状（始终 {@code code:200}，降级也不中断商详页）：
     * <ul>
     *   <li>有摘要 ⇒ mall-ai 的 {@code data} 原样透传（{@code summary/basedOn/pros/cons/cached/traceId}）；</li>
     *   <li>分析证据不足 ⇒ {@code {reason: insufficient-evidence}}（该结论不经过模型）；</li>
     *   <li>功能未配置 ⇒ {@code {reason: summary-disabled}}；对端 5xx/不可达 ⇒ {@code {reason: http-XXX / unreachable}}（只记 warn 日志）。</li>
     * </ul>
     */
    public Map<String, Object> productSummary(Long productId) {
        if (restClient == null) {
            return Map.of("reason", "summary-disabled");
        }
        if (productId == null || productId <= 0) {
            return Map.of("reason", "bad-request");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("productId", productId);
        PmsProduct product = productMapper.selectByPrimaryKey(productId);
        body.put("productName", product != null && product.getName() != null ? product.getName() : "");
        List<Map<String, Object>> aspectRows = commentAiDao.selectAspectRowsForSummary(productId);
        List<Map<String, Object>> aspects = new ArrayList<>();
        if (aspectRows != null) {
            aspectRows.stream().limit(MAX_ASPECT_ROWS).forEach(row -> {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("aspect", String.valueOf(row.get("aspect")));
                a.put("positiveCount", ((Number) row.get("positiveCount")).intValue());
                a.put("negativeCount", ((Number) row.get("negativeCount")).intValue());
                aspects.add(a);
            });
        }
        body.put("aspects", aspects);
        body.put("analyzedCount", commentAiDao.countAnalyzedComments(productId));

        try {
            ResponseEntity<String> response = restClient.post()
                    .uri("/analysis/summary")
                    .header("X-Mall-Internal-Token", internalToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toEntity(String.class);
            JsonNode root = objectMapper.readTree(response.getBody() == null ? "{}" : response.getBody());
            JsonNode data = root.path("data");
            if (data.isObject()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = objectMapper.convertValue(data, Map.class);
                return payload;
            }
            String reason = root.path("reason").asText("no-data");
            LOGGER.info("product_id={} 摘要按设计不出话（reason={} analyzed={}）", productId, reason, body.get("analyzedCount"));
            return Map.of("reason", reason, "cached", false);
        } catch (RestClientResponseException e) {
            LOGGER.warn("product_id={} 摘要口回 HTTP {} ⇒ 降级（摘要等缓存/TTL，商详页照常）",
                    productId, e.getStatusCode().value());
            return Map.of("reason", "http-" + e.getStatusCode().value());
        } catch (Exception e) {
            LOGGER.warn("product_id={} 摘要口不可达（{}）⇒ 降级", productId, e.getClass().getSimpleName());
            return Map.of("reason", "unreachable");
        }
    }
}
