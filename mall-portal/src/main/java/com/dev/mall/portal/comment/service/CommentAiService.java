package com.dev.mall.portal.comment.service;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.comment.dao.PortalCommentAiDao;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 评价提交后的 AI 分析：调用 mall-ai 的 {@code POST /analysis/comment} 分析评价内容，
 * 把情感倾向、方面标签、关键词、质量分、可疑面与模型名六个字段回写到 pms_comment，
 * 并重算商品维度的评价聚合。
 *
 * <p>提交触发的分析在事务提交后异步执行：分析需要读到已提交的评价行，而提交评价本身不应被模型调用拖住，
 * 因此挂在 afterCommit 上、由有界线程池执行，提交评价的接口照常返回。
 *
 * <p>只有模型明确返回 analyzed=true 时才写库；模型不可用或响应不合规时这六个字段保持 NULL，
 * 只记日志与失败记录，让“没分析成”与“分析结果是中性”在数据上可以区分。
 * 回写按主键 UPDATE，聚合按商品全量重算，重复分析同一条评价不会重复计数。
 * 分析及其后续副作用（聚合重算、摘要作废）失败都不抛回业务线程。
 */
@Service
public class CommentAiService {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommentAiService.class);

    /** 分析失败计数的指标名，供监控采集；评价 id 只写日志，不进指标。 */
    static final String METRIC_FAILED = "comment.ai.analyze.fail";
    private static final int KEYWORDS_MAX_CHARS = 200;
    private static final int ASPECT_RECOMPUTE_LIMIT = 500;
    /**
     * 按 product_id 分片的锁，固定 64 把。
     *
     * <p>不用“每个商品一把锁放进 Map”：商品数只增不减，那样的 Map 会无界增长。
     * 两个商品落到同一把锁只会让它们的聚合短暂互斥，结果不受影响。
     */
    private final Object[] aspectLocks = stripedLocks(64);

    private static Object[] stripedLocks(int stripes) {
        Object[] locks = new Object[stripes];
        for (int i = 0; i < stripes; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private final PortalCommentAiDao commentAiDao;

    /**
     * 评价 AI 分析的失败记录（表 pms_comment_ai_fail_log），可选依赖。
     *
     * <p>刻意用字段注入而不是构造参数：多处测试直接 new 本类，加构造参数会让这些测试无法编译。
     * 为 null 时（例如测试没有注入）跳过所有失败记录，主链路照常执行。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.dev.mall.portal.comment.dao.CommentAiFailLogDao commentAiFailLogDao;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 配置了 mall.ai.base-url 才有客户端；未配置表示该功能未启用，评价提交照常，只是不做分析。 */
    private final RestClient restClient;
    /**
     * 回复建议专用的第二个客户端。不复用 {@link #restClient} 是刻意的：
     * 分析链路的读超时默认 20 秒，面向后台异步；而起草回复建议是运营点击后同步等待文本的接口，
     * 读超时默认 60 秒。共用客户端会让起草请求先被分析那档超时掐断，而服务端仍在生成，
     * 表现为偶发超时，很难排查。
     */
    private final RestClient suggestClient;
    private final String internalToken;
    private final ExecutorService pool;
    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong written = new AtomicLong();

    /**
     * 六参构造：供测试直接 new 使用，后两个超时取固定默认值。
     * 生产装配走下面的八参构造。
     */
    public CommentAiService(PortalCommentAiDao commentAiDao, String baseUrl, String internalToken,
                            int connectTimeoutMs, int readTimeoutMs, int queueSize) {
        this(commentAiDao, baseUrl, internalToken, connectTimeoutMs, readTimeoutMs, queueSize, 5000, 60000);
    }

    /**
     * 生产装配用构造。本类有两个构造器，必须显式标注 {@code @Autowired}，
     * 否则 Spring 无法判断用哪个，会退回寻找无参构造并导致整个上下文启动失败。
     *
     * <p>未配置 mall.ai.base-url 时不创建 HTTP 客户端，分析功能视为关闭。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public CommentAiService(PortalCommentAiDao commentAiDao,
                            @Value("${mall.ai.base-url:}") String baseUrl,
                            @Value("${mall.internal.token:}") String internalToken,
                            @Value("${mall.ai.comment-analysis.connect-timeout-ms:500}") int connectTimeoutMs,
                            @Value("${mall.ai.comment-analysis.read-timeout-ms:20000}") int readTimeoutMs,
                            @Value("${mall.ai.comment-analysis.queue-size:200}") int queueSize,
                            @Value("${mall.ai.comment-reply-suggestion.connect-timeout-ms:5000}") int suggestConnectMs,
                            @Value("${mall.ai.comment-reply-suggestion.read-timeout-ms:60000}") int suggestReadTimeoutMs) {
        this.commentAiDao = commentAiDao;
        this.internalToken = internalToken;
        this.pool = new ThreadPoolExecutor(1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize), r -> {
            Thread t = new Thread(r, "comment-ai-analyze");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
        if (baseUrl == null || baseUrl.isBlank()) {
            this.restClient = null;
            this.suggestClient = null;
            LOGGER.warn("未配 mall.ai.base-url ⇒ 评价分析功能未开（评价提交照常，六列保持 NULL）");
        } else {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(connectTimeoutMs);
            factory.setReadTimeout(readTimeoutMs);
            this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
            SimpleClientHttpRequestFactory suggestFactory = new SimpleClientHttpRequestFactory();
            suggestFactory.setConnectTimeout(suggestConnectMs);
            suggestFactory.setReadTimeout(suggestReadTimeoutMs);
            this.suggestClient = RestClient.builder().baseUrl(baseUrl).requestFactory(suggestFactory).build();
            LOGGER.info("评价分析口就绪 base_url={} connect={}ms read={}ms queue={}｜回复建议 read={}ms",
                    baseUrl, connectTimeoutMs, readTimeoutMs, queueSize, suggestReadTimeoutMs);
        }
    }

    /**
     * 在事务提交之后把这条评价排入分析队列。调用方（评价提交）不等待分析结果。
     * 没有事务上下文时（例如单元测试直接调用）立即排队。
     */
    public void analyzeAfterCommit(PmsComment comment) {
        if (restClient == null || comment == null || comment.getId() == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            final Long commentId = comment.getId();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit(commentId);
                }
            });
        } else {
            submit(comment.getId());
        }
    }

    /**
     * 写失败记录（旁路数据）：先累加已有的未决记录，影响 0 行才插入新行。
     *
     * <p>整段自行捕获异常：写失败记录本身失败不能丢掉分析结果，也不能把异常抛回业务线程。
     *
     * @param attemptedAction 已经判定要执行的动作（analyze / reanalyze）；
     *                        执行之前就被丢弃的（队列满、停机）传 {@code null}
     */
    private void recordAnalysisFailure(Long commentId, Long productId, String failReason,
                                       String attemptedAction, String lastError) {
        if (commentAiFailLogDao == null || commentId == null) {
            return;
        }
        String err = truncate(lastError);
        try {
            int updated = commentAiFailLogDao.bumpPending(commentId, failReason, attemptedAction, err, 1);
            if (updated == 0) {
                try {
                    commentAiFailLogDao.insertFailure(commentId, productId, failReason, attemptedAction, err, 1);
                } catch (org.springframework.dao.DuplicateKeyException e) {
                    // 累加 0 行到插入之间的并发窗口：另一条链先插了未决记录，
                    // 表上的唯一索引（虚拟列 pending_key + uk_pending_comment）把第二条挡在这里。
                    // 退回累加：并发时只保留一行，尝试次数照常累加，不丢这次失败。
                    commentAiFailLogDao.bumpPending(commentId, failReason, attemptedAction, err, 1);
                }
            }
        } catch (Exception e) {  // noqa: 失败记录是旁路数据，写入失败不影响主流程
            LOGGER.warn("comment_id={} 失败账写入失败（旁账，忽略）：{}", commentId, e.getClass().getSimpleName());
        }
    }

    /** 分析成功时把这条评价的未决失败记录标为已解决（保留行，不删除）；异常同样自行吞掉，不影响已成功的分析。 */
    private void resolveAnalysisFailure(Long commentId) {
        if (commentAiFailLogDao == null || commentId == null) {
            return;
        }
        try {
            commentAiFailLogDao.resolveByComment(commentId);
        } catch (Exception e) {  // noqa: 旁路数据，标记失败记录失败也不影响主流程
            LOGGER.warn("comment_id={} 失败账销账失败（旁账，忽略）：{}", commentId, e.getClass().getSimpleName());
        }
    }

    /** 把一条评价排入分析队列；队列已满时跳过并记一条失败记录。 */
    private void submit(Long commentId) {
        try {
            submitted.incrementAndGet();
            pool.execute(new AnalyzeTask(commentId));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 有界队列已满：这次不分析，六列保持 NULL；评价下次重新提交时还有机会
            LOGGER.warn("评价分析队列已满，跳过 comment_id={}（已提交 {} 条）", commentId, submitted.get());
            // 尚未执行就被丢弃，attempted_action 只能传 null
            recordAnalysisFailure(commentId, null, "queue_full", null, "RejectedExecutionException（队列已满）");
        }
    }

    /**
     * 排队任务自带 commentId：停机时 shutdownNow() 返回的是队列里尚未开始的任务，
     * 需要知道它对应哪条评价才能记失败记录，用 lambda 取不回参数，因此保留这个具名任务类。
     */
    private final class AnalyzeTask implements Runnable {
        private final Long commentId;

        AnalyzeTask(Long commentId) {
            this.commentId = commentId;
        }

        Long commentId() {
            return commentId;
        }

        @Override
        public void run() {
            analyzeOne(commentId, "analyze");
        }
    }

    /**
     * 同步重跑一条评价的分析，路径与提交触发完全相同：取数 → 调分析接口 → 回写六列 → 重算聚合。
     *
     * <p>提交触发是异步的且不返回结果；需要当场拿到结果时（例如运营手动重跑）走这个入口。
     * 它是同步的，一次调用最长等一个分析往返。
     */
    public AnalyzeOutcome reanalyze(Long commentId) {
        if (restClient == null) {
            return new AnalyzeOutcome(false, "disabled", null);
        }
        return analyzeOne(commentId, "reanalyze");
    }

    /** 一次分析的结果；异步路径忽略它，同步重分析入口用它回报结果。 */
    public record AnalyzeOutcome(boolean analyzed, String reason, Long productId) {
    }

    /** 一次回复建议的结果。text 只在 ok=true 时有值；失败只返回 reason，不用占位话术。 */
    public record SuggestionOutcome(boolean ok, String text, String reason) {
    }

    /**
     * 给一条评价起草商家回复建议。不写库：pms_comment 没有保存建议回复的列，
     * 而这个需求只是“运营看着别扭、想有句话可改”，起草完复制即可，是否采用由人决定。
     *
     * <p>功能未开启（未配置 base-url）或取不到评价正文时一次模型都不调用，直接返回失败原因。
     */
    public SuggestionOutcome suggestReply(Long commentId) {
        if (suggestClient == null) {
            return new SuggestionOutcome(false, "", "disabled");
        }
        PmsComment comment = commentAiDao.selectForAnalysis(commentId);
        if (comment == null || comment.getContent() == null || comment.getContent().isBlank()) {
            LOGGER.info("comment_id={} 取不到可起草的正文 ⇒ 不调模型", commentId);
            return new SuggestionOutcome(false, "", "no-content");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("commentId", commentId);
        body.put("productName", comment.getProductName() == null ? "" : comment.getProductName());
        body.put("content", comment.getContent());
        try {
            ResponseEntity<String> response = suggestClient.post()
                    .uri("/analysis/reply-suggestion")
                    .header("X-Mall-Internal-Token", internalToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toEntity(String.class);
            JsonNode data = objectMapper.readTree(response.getBody() == null ? "{}" : response.getBody())
                    .path("data");
            boolean ok = data.path("ok").asBoolean(false);
            String text = data.path("suggestedReply").asText("");
            String reason = data.path("reason").asText(ok ? "" : "unknown");
            // 可用 = 服务端说成功，且确实有一段可复制的文本。只判 ok 时，
            // 服务端返回 ok=true、suggestedReply="   " 会把空白当成草稿送到后台弹窗，
            // 运营看到的是“起草成功但没有字”。空白也算不可用，reason 记作 blank-draft。
            boolean usable = ok && !text.isBlank();
            if (ok && !usable) {
                reason = "blank-draft";
            }
            // 没有起草成功就只返回原因，不在这里编一句“感谢反馈”占位
            LOGGER.info("comment_id={} 回复建议 ok={} usable={} reason={} chars={}", commentId, ok, usable, reason, text.length());
            return new SuggestionOutcome(usable, usable ? text : "", reason);
        } catch (Exception e) {
            LOGGER.warn("comment_id={} 回复建议这一跳失败：{}", commentId, e.getClass().getSimpleName());
            return new SuggestionOutcome(false, "", e.getClass().getSimpleName());
        }
    }

    /**
     * 补扫：把从未成功分析过的评价重新排入分析队列，由定时任务调用。
     *
     * <p>分析失败不写“已尝试”标记，因此下一轮还会被捞到并重试；只有终态（评价没有正文）才标记，
     * 避免反复空跑。排队复用现有的 {@link #submit(Long)}，线程池满就是这一轮没排上，不另建队列。
     *
     * @param batch         一轮最多排入的条数，由调用方从配置读取
     * @param quietPeriodMs 只捞早于该时长的评价，给刚提交的正常异步路径留出余量
     * @param maxAttempts   失败记录表存在时生效的重试上限，已尝试次数达到上限的评价不再被捞（小于等于 0 表示不封顶）；
     *                      表不存在时忽略此参数
     * @return 这一轮实际排入队列的条数（0 表示没有候选，或分析功能未启用）
     */
    public int requeueUnanalyzed(int batch, long quietPeriodMs, int maxAttempts) {
        if (restClient == null || batch <= 0) {
            // 未配置 base-url 表示功能关闭：不空跑查询，也不把评价刷成“试过但没结果”
            return 0;
        }
        java.util.Date before = new java.util.Date(System.currentTimeMillis() - quietPeriodMs);
        // 重试上限只在失败记录表存在时生效
        Integer cap = maxAttempts > 0 && failLogReady() ? maxAttempts : null;
        java.util.List<Long> ids = commentAiDao.selectNeverAttemptedIds(before, batch, cap);
        int queued = 0;
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            submit(id);
            queued++;
        }
        if (queued > 0) {
            LOGGER.info("评价分析补扫：排队 {} 条（静默窗口 {}ms，单轮上限 {} 条）", queued, quietPeriodMs, batch);
        }
        return queued;
    }

    /**
     * 判断失败记录表是否存在：只查 information_schema，不读写业务表，因此在未建表的库上也能安全调用。
     * 表不存在、探测本身抛异常或依赖未注入都返回 false，调用方据此退回不封顶的行为。
     */
    private boolean failLogReady() {
        if (commentAiFailLogDao == null) {
            return false;
        }
        try {
            return commentAiFailLogDao.countFailLogTable() > 0;
        } catch (Exception e) {
            LOGGER.warn("失败账表探测失败（本轮不封顶，fail-open）：{}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 通知 mall-ai 立即作废某个商品的评价摘要缓存（{@code POST /analysis/summary/invalidate}）。
     *
     * <p>失败只记一行警告：此时分析已经成功、六列已经写回，作废失败不能让整条链变成失败；
     * 最坏结果是摘要等缓存自然过期，这是可接受的降级。
     *
     * <p>功能未开启时先返回，避免每条评价都走一遍异常路径、把日志刷满。
     */
    void invalidateSummary(Long productId) {
        if (restClient == null) {
            return;
        }
        try {
            restClient.post()
                    .uri("/analysis/summary/invalidate")
                    .header("X-Mall-Internal-Token", internalToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(java.util.Map.of("productId", productId))
                    .retrieve()
                    .toEntity(String.class);
        } catch (Exception e) {  // noqa: 作废失败只记日志，不影响已经成功的分析结果
            LOGGER.warn("product_id={} 摘要缓存作废失败（摘要会等 TTL 自然过期）：{}", productId, e.getClass().getSimpleName());
        }
    }

    /** 取一条评价 → 调分析接口 → 回写六列并重算聚合。任何失败都只记日志与失败记录，不抛给调用方。 */
    AnalyzeOutcome analyzeOne(Long commentId, String attemptedAction) {
        // 分析一旦成功，后面任何副作用（聚合重算 / 摘要作废）再抛异常都不许重新记一条失败记录，
        // 否则同一条评价会同时留下一行已解决和一行新的未决。
        boolean succeeded = false;
        try {
            PmsComment comment = commentAiDao.selectForAnalysis(commentId);
            if (comment == null || comment.getContent() == null || comment.getContent().isBlank()) {
                LOGGER.info("comment_id={} 取不到可分析的正文，跳过", commentId);
                // 没有正文是终态（正文不会再出现）：记录分析时间，把它移出补扫候选，
                // 否则补扫每轮都会重新捞它、白走一次链路。只记时间不写六列，聚合不会读到空行；
                // 标记本身失败也不影响分析链。
                try {
                    commentAiDao.markAttempt(commentId);
                } catch (Exception e) {
                    LOGGER.warn("comment_id={} 终态盖章失败（下一轮补扫还会试）：{}", commentId, e.getClass().getSimpleName());
                }
                return new AnalyzeOutcome(false, "no-content", comment == null ? null : comment.getProductId());
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("commentId", commentId);
            body.put("productId", comment.getProductId());
            body.put("productName", comment.getProductName());
            body.put("content", comment.getContent());
            body.put("star", comment.getStar());

            ResponseEntity<String> response = restClient.post()
                    .uri("/analysis/comment")
                    .header("X-Mall-Internal-Token", internalToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toEntity(String.class);
            JsonNode data = objectMapper.readTree(response.getBody() == null ? "{}" : response.getBody()).path("data");
            if (!data.path("analyzed").asBoolean(false)) {
                // 模型返回没分析成就不写库（六列保持 NULL），只留一行可核对的日志
                LOGGER.warn("comment_id={} 未分析成（reason={}）⇒ 不写回", commentId, data.path("reason").asText("?"));
                return new AnalyzeOutcome(false, data.path("reason").asText("?"), comment.getProductId());
            }
            int rows = commentAiDao.updateCommentAi(commentId,
                    data.path("sentiment").asText(""),
                    toAspectsJson(data.path("aspects")),
                    joinKeywords(data.path("keywords")),
                    data.path("quality").isInt() ? data.path("quality").asInt() : null,
                    // 可疑面只有 mall-ai 真给了字符串才写；缺字段、null 或非文本都写 NULL（表示未判定）。
                    // 不能用空串或默认 normal 兜底，那等于给每条评价都盖一个“正常”的结论。
                    data.path("suspicion").isTextual() ? data.path("suspicion").asText(null) : null,
                    data.path("model").asText(""));
            written.incrementAndGet();
            // 分析成功：把这条评价名下所有未决失败记录标为已解决（保留行，异常自行吞掉）
            resolveAnalysisFailure(commentId);
            succeeded = true;
            LOGGER.info("comment_id={} 分析已回写（rows={} sentiment={} aspects={} keywords={}）",
                    commentId, rows, data.path("sentiment").asText(""), data.path("aspects").size(),
                    data.path("keywords").size());
            if (comment.getProductId() != null) {
                recomputeAspects(comment.getProductId());
                // 结论变了，商品的评价摘要必须立即过期，不能停在旧结论上直到缓存自然失效。
                // 作废失败只记日志，不影响已经成功的分析；调用点已在 productId 非空的分支内，无需再判空。
                invalidateSummary(comment.getProductId());
            }
            return new AnalyzeOutcome(true, null, comment.getProductId());
        } catch (RestClientResponseException e) {
            LOGGER.warn("comment_id={} 分析口回 HTTP {} ⇒ 不写回", commentId, e.getStatusCode().value());
            if (!succeeded) {
                recordAnalysisFailure(commentId, null, "http_status", attemptedAction,
                        "HTTP " + e.getStatusCode().value());
            }
            return new AnalyzeOutcome(false, "http-" + e.getStatusCode().value(), null);
        } catch (Exception e) {  // noqa: 连不上、超时、响应形状不对都不抛回业务线程
            // 只记最外层异常类名分不清根因（例如 MyBatisSystemException 底下可能是 SQL 语法、
            // JSON 列或空参数问题），因此取到最内层 cause 一并打印。
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            LOGGER.warn("comment_id={} 分析失败（{}/{}: {}）⇒ 不写回", commentId,
                    e.getClass().getSimpleName(), root.getClass().getSimpleName(), truncate(root.getMessage()));
            // 分两类：连接、超时、响应形状问题记为 transport；回写六列本身抛异常（如 SQL 错误）记为 task_error
            String reason = (e instanceof org.springframework.web.client.RestClientException) ? "transport" : "task_error";
            if (!succeeded) {
                recordAnalysisFailure(commentId, null, reason, attemptedAction,
                        e.getClass().getSimpleName() + "/" + root.getClass().getSimpleName() + ": " + truncate(root.getMessage()));
            }
            return new AnalyzeOutcome(false, e.getClass().getSimpleName(), null);
        }
    }

    /**
     * 商品维度的 pros/cons 聚合：按商品全量重算。
     *
     * <p>重算而不是累加：同一条评价可能被重复分析（正文修改后重跑），累加会把同一票算两遍；
     * 重算的输入始终是“该商品当前全部已分析的行”，天然幂等。
     *
     * <p>同一商品的聚合必须串行：两个线程同时分析同一商品的两条评价时，谁最后写谁赢，
     * 而后写者可能拿着前者提交之前的旧读视图（逐条 upsert、整段无事务），计数会永久偏小，
     * 不会因为之后再分析一条而自动纠正。触发面不止线程池：同步重分析走的是 HTTP 请求线程，
     * 与池内线程天然可以并发。
     *
     * <p>没有加分布式锁：portal 按单进程部署，条带锁覆盖的就是全部真实并发；跨实例部署需要
     * 换成数据库侧加锁（SELECT ... FOR UPDATE 或把重算包进事务），目前没有做。
     * 条带数固定 64，不同商品照常并行。
     */
    void recomputeAspects(Long productId) {
        if (productId == null) {
            return;
        }
        synchronized (aspectLocks[Math.floorMod(productId, aspectLocks.length)]) {
            recomputeLocked(productId);
        }
    }

    private void recomputeLocked(Long productId) {
        List<Map<String, Object>> rows = commentAiDao.selectAnalyzedAspectsByProduct(productId);
        Map<String, int[]> counts = new HashMap<>();   // aspect -> [正面数, 负面数, 总数]
        for (Map<String, Object> row : rows) {
            Object raw = row.get("aspectsJson");
            if (raw == null) {
                continue;
            }
            JsonNode aspects;
            try {
                aspects = objectMapper.readTree(String.valueOf(raw));
            } catch (Exception e) {
                LOGGER.warn("product_id={} 的 ai_aspects 不是合法 JSON ⇒ 该行不计入聚合", productId);
                continue;
            }
            for (JsonNode item : aspects) {
                String aspect = item.path("aspect").asText("");
                String polarity = item.path("polarity").asText("");
                if (aspect.isEmpty()) {
                    continue;
                }
                int[] cell = counts.computeIfAbsent(aspect, k -> new int[3]);
                if ("positive".equals(polarity)) {
                    cell[0]++;
                } else if ("negative".equals(polarity)) {
                    cell[1]++;
                }
                cell[2]++;
            }
        }
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            commentAiDao.upsertAspectCount(productId, e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]);
        }
        commentAiDao.deleteAspectsNotIn(productId, new ArrayList<>(counts.keySet()));
        LOGGER.info("product_id={} 聚合已重算：aspects={} 源行={}", productId, counts.size(), rows.size());
    }

    /** 日志里最多保留前 300 个字符，避免整段响应体或异常消息把日志撑大。 */
    private String truncate(String text) {
        if (text == null) {
            return "null";
        }
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    /** 把模型返回的方面数组序列化成 JSON；缺失或不是数组时写空数组，避免落非法内容。 */
    private String toAspectsJson(JsonNode aspects) {
        return aspects == null || !aspects.isArray() ? "[]" : aspects.toString();
    }

    /** 把关键词数组拼成逗号分隔的字符串，最长保留 200 个字符。 */
    private String joinKeywords(JsonNode keywords) {
        if (keywords == null || !keywords.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode k : keywords) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(k.asText(""));
        }
        String joined = sb.toString();
        return joined.length() > KEYWORDS_MAX_CHARS ? joined.substring(0, KEYWORDS_MAX_CHARS) : joined;
    }

    /** 提交到队列的评价条数与成功回写的条数，用于监控与测试。 */
    public long submittedCount() {
        return submitted.get();
    }

    public long writtenCount() {
        return written.get();
    }

    /**
     * 停止线程池：先等 5 秒，仍未结束后强制中断。
     *
     * <p>停机时还在队列里、尚未开始执行的任务按 fail_reason=shutdown 记一条失败记录；
     * 正在执行的那条会被中断，由分析逻辑自身的异常分支记为 task_error。
     */
    @PreDestroy
    public void shutdown() {
        pool.shutdown();
        List<Runnable> dropped = List.of();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                dropped = pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            dropped = pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // 停机时尚未开始执行就被丢弃的排队任务也要记失败记录（attempted_action 传 null，
        // 与队列满时相同：那时还没判定该分析还是该跳过）。
        // 正在执行的那条是被中断的，由分析逻辑的异常分支记为 task_error，不在这里改写它的原因。
        for (Runnable r : dropped) {
            if (r instanceof AnalyzeTask task) {
                recordAnalysisFailure(task.commentId(), null, "shutdown", null,
                        "RejectedExecutionException 之外的丢失：停机时队列里的残留");
            }
        }
        if (!dropped.isEmpty()) {
            LOGGER.warn("停机丢弃 {} 条待分析评价（已按 fail_reason=shutdown 落账）", dropped.size());
        }
    }
}
