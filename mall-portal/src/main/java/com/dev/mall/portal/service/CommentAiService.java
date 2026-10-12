package com.dev.mall.portal.service;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.dao.PortalCommentAiDao;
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
 * A5 第二片：**评价提交之后**调 mall-ai 做分析，并把结果回写 `pms_comment` 的六列（T-54）+ 重算商品维度聚合（T-55）。
 *
 * <p>四条设计约束（与 A5 卡的判据一一对应）：
 * <ol>
 *   <li><b>提交之后才动手</b>：分析要读已提交的评价行，而且**评价提交本身不该被模型拖住**
 *       （判据⑥）⇒ 挂 {@code afterCommit} + 有界线程池，评价接口照常 200。</li>
 *   <li><b>不写"没分析成"</b>（判据③）：只有在响应 `analyzed=true` 时才回写；模型不可用/解析不合规的响应
 *       （`analyzed=false`）**只记日志与计数**，六列保持 NULL —— "没分析成"和"分析结果是中性"在数据上必须能分开。</li>
 *   <li><b>幂等</b>（判据④）：回写是按主键 UPDATE；聚合是**按商品重算**（读该商品全部已分析行再 upsert），
 *       ⛔ 不做增量累加 —— 否则重复分析同一条会重复计数。</li>
 *   <li><b>分析不给用户看的东西兜底</b>：失败只落日志与 metric，⛔ 不抛回业务线程（与 ES 同步那条乙案同分寸）。</li>
 * </ol>
 *
 * <p>⚠️ 触发源：本类走的是**D53/D54 那条「afterCommit + 异步 HTTP」**，不是卡面写的 MQ（见 A5 卡的冲突登记）。
 */
@Service
public class CommentAiService {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommentAiService.class);

    /** 失败计数指标名；tag 只有 stage，基数有上界（comment_id 留在日志里）。 */
    static final String METRIC_FAILED = "comment.ai.analyze.fail";
    private static final int KEYWORDS_MAX_CHARS = 200;
    private static final int ASPECT_RECOMPUTE_LIMIT = 500;
    /**
     * 🔴 批133：按 `product_id` 的**条带锁**，固定 64 枚。
     * 刻意不是"每个商品一把放 Map 里"——那是无界增长（商品数只涨不回收）；
     * 条带撞车（两个商品落到同一把）只会让二者短暂互斥，⛔ 不会出错，也不会把不同商品全串起来。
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
     * 批200 · 评价 AI 分析的**失败账**（批165 变更单落码；表 {@code pms_comment_ai_fail_log}）。
     *
     * <p>🔴 <b>@Autowired 字段注入，⛔ 不进构造子</b> —— 本类有多处手搓夹具直接 {@code new}（批166 的教训），
     * 加构造参数会把它们一并打红。为 null 时（夹具没注入）所有写账自动跳过，链照常跑。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.dev.mall.portal.dao.CommentAiFailLogDao commentAiFailLogDao;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 配了 base-url 才有客户端；没配 = 这功能没开（⛔ 不是起不来，评价提交照常）。 */
    private final RestClient restClient;
    /**
     * 批259 · 回复建议专用的第二枚客户端。🔴 不复用 {@link #restClient} 是刻意的：
     * 分析那一路的读超时（35 s）配的是**后台异步链**，而起草是**运营点一下要当场看到文本**的同步口，
     * mall-ai 侧单发上限 4000 tok / 等待 45 s（`comment_analysis.py:64-73` 那把一手读数）——
     * 复用会把这一跳在 35 s 掐断，而 45 s 那一头还在等（症状是"偶尔返回超时"，最难查的那种）。
     */
    private final RestClient suggestClient;
    private final String internalToken;
    private final ExecutorService pool;
    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong written = new AtomicLong();

    /**
     * 六参重载：给**手搓夹具**用的（本类注释里那条批166 的教训 —— 加构造参数会把多处
     * {@code new CommentAiService(...)} 一并打红）。默认值与上面 {@code @Value} 的缺省**逐字相同**，
     * ⛔ 不是"兼容旧签名"的万金油：生产装配走的还是那个八参构造子。
     */
    public CommentAiService(PortalCommentAiDao commentAiDao, String baseUrl, String internalToken,
                            int connectTimeoutMs, int readTimeoutMs, int queueSize) {
        this(commentAiDao, baseUrl, internalToken, connectTimeoutMs, readTimeoutMs, queueSize, 5000, 60000);
    }

    /** 🔴 批260 现证：本类有**两个**构造子后 Spring 无法自行抉择 ⇒ 退回找无参构造 ⇒ 整个 portal 上下文起不来
     *     （{@code NoSuchMethodException: CommentAiService.<init>()}，症状是"IT 里全部 Bean 创建失败"，
     *     而门禁一条不红 —— 单测都是手搓 new）。⇒ 生产装配那枚必须显式 {@code @Autowired}。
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
     * 在**事务提交之后**把这条评价排进分析队列。调用方（评价提交）不等待分析结果。
     * 没有事务上下文时（例如单测直调）立即排队 —— 与 ES 同步那条"尽力"口径一致。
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
     * 批200 · 写失败账（**旁账**）：先 {@code bumpPending}（已有 PENDING 就累加次数），影响 0 行才 {@code insertFailure}。
     *
     * <p>🔴 整段自包 try：⛔ 不许因为写账失败而把分析结果丢掉，也不许把异常抛回业务线程
     * （AGENTS「副作用不许打断主流程」，与 {@code invalidateSummary} 同一处置）。
     *
     * @param attemptedAction 已经判过"该分析还是该跳过"的那一次：analyze / reanalyze；
     *                        执行之前就被丢的（队列满/停机）传 {@code null} —— ⛔ 不假装知道当时要做哪一步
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
                    // 🔴 批323 甲：bump 影响 0 行到 insert 之间的并发窗口 —— 另一条链先插了 PENDING，
                    //    表上的唯一索引（虚拟列 pending_key + uk_pending_comment）把第二条挡在这里。
                    //    降级回 bump：语义 = 并发两条只留一行、attempts 累加（而不是静默丢掉这一次失败读数）。
                    commentAiFailLogDao.bumpPending(commentId, failReason, attemptedAction, err, 1);
                }
            }
        } catch (Exception e) {  // noqa: 旁账，⛔ 不许打断主流程
            LOGGER.warn("comment_id={} 失败账写入失败（旁账，忽略）：{}", commentId, e.getClass().getSimpleName());
        }
    }

    /** 批200 · 分析成功 ⇒ 销账（标 RESOLVED，行不删）；同样自包 try，⛔ 不许把已成功的分析带回失败。 */
    private void resolveAnalysisFailure(Long commentId) {
        if (commentAiFailLogDao == null || commentId == null) {
            return;
        }
        try {
            commentAiFailLogDao.resolveByComment(commentId);
        } catch (Exception e) {  // noqa: 旁账
            LOGGER.warn("comment_id={} 失败账销账失败（旁账，忽略）：{}", commentId, e.getClass().getSimpleName());
        }
    }

    private void submit(Long commentId) {
        try {
            submitted.incrementAndGet();
            pool.execute(new AnalyzeTask(commentId));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 有界队列满了：这条评价这次不分析（下次它被重新提交时还有机会；六列保持 NULL 是诚实的）
            LOGGER.warn("评价分析队列已满，跳过 comment_id={}（已提交 {} 条）", commentId, submitted.get());
            // 批200 · 记失败账：执行之前就被丢的 ⇒ attempted_action 传 null（⛔ 不假装知道当时要做哪一步）
            recordAnalysisFailure(commentId, null, "queue_full", null, "RejectedExecutionException（队列已满）");
        }
    }

    /**
     * 排队任务**自带 comment_id**（批216）：`shutdown()` 要把"停机时还没开始跑就被丢的那几条"落成
     * `fail_reason=shutdown` 的账，而裸 lambda 从 `shutdownNow()` 返回的清单里**取不回**它是哪条评价。
     * ⛔ 别改回 lambda —— 那会让这一支静默失效（判据 `CommentAiShutdownFailLogIT` 会红）。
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
     * **同步**重跑一条评价的分析（取值路径与提交触发完全同一条）：取数 → 调分析口 → 回写六列 → 重算聚合。
     *
     * <p>为什么要这个口：提交时的触发是异步的（`afterCommit` + 线程池），跑完什么都不回；
     * 而"同一条评价重复分析 = 覆盖、不产生重复计数"（判据④）需要有人**当场**把链跑一遍并看到结果 ——
     * 运维/巡检与 ES 失败账重放同性质。⚠️ 它是同步的，一次调用最长等一个分析往返（当前 50 s）。
     */
    public AnalyzeOutcome reanalyze(Long commentId) {
        if (restClient == null) {
            return new AnalyzeOutcome(false, "disabled", null);
        }
        return analyzeOne(commentId, "reanalyze");
    }

    /** 一次分析的结果；异步路径忽略它，重分析口用它回报。 */
    public record AnalyzeOutcome(boolean analyzed, String reason, Long productId) {
    }

    /** 批259 · 一次回复建议的结果。`text` 只在 `ok=true` 时有值；失败只回 reason（⛔ 不回占位话术）。 */
    public record SuggestionOutcome(boolean ok, String text, String reason) {
    }

    /**
     * 批259 · 给一条评价起草**商家回复建议**（A5 第三片）。🔴 **一个字节都不写库**：
     * 归档稿想要的那列 `suggested_reply` 在 `pms_comment` 没有位（加列 = DDL，AGENTS §2 我方无执行权），
     * 而这一格的真实需求是"运营看着别扭、想有句话可改" ⇒ 起草完当场复制就够，
     * 与 A6.2 营销建议同形（只出建议，落不落由人决定）。
     *
     * <p>三条不花的钱：{@code suggestClient} 没配（功能没开）/ 取不到正文 ⇒ **一次模型都不打**，
     * 直接回 reason —— 与「证据不足不生成」那条纪律同源。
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
            // 🔴 可用 = 对面说成功 **且** 真有一段可复制的文本。本批自己的判据现证：只判 `ok` 时，
            //    对面回 `ok=true, suggestedReply="   "` 会把三个空格当草稿一路递到后台弹窗（textarea 里一片空白，
            //    运营读到的是"起草成功但没有字"）。⇒ 空白也收成不可用，且 reason 由我们起名（blank-draft）。
            boolean usable = ok && !text.isBlank();
            if (ok && !usable) {
                reason = "blank-draft";
            }
            // 🔴 没起草成就只回 reason，⛔ 不许在这里替它编一句"感谢反馈"顶上
            LOGGER.info("comment_id={} 回复建议 ok={} usable={} reason={} chars={}", commentId, ok, usable, reason, text.length());
            return new SuggestionOutcome(usable, usable ? text : "", reason);
        } catch (Exception e) {
            LOGGER.warn("comment_id={} 回复建议这一跳失败：{}", commentId, e.getClass().getSimpleName());
            return new SuggestionOutcome(false, "", e.getClass().getSimpleName());
        }
    }

    /**
     * 批166 · **自愈补扫**：把"从没成功试过"的评价重新排进分析队列（由 `CommentAiSweepTask` 定时叫一次）。
     *
     * <p>🔴 为什么要有它（也为什么**不**建失败账表）：改前分析失败是彻底静默的 —— 三处失败点
     * （线程池满 / mall-ai 回非 2xx / 连不上·超时）都只 `log + metric`，那条评价此后再没人管，
     * 于是"分析失败"与"分析完但没抽出维度"在库里长得一模一样。批165 为此出了一份**纸面**建表单，但用户 10-01
     * 在 **D77** 已经给过一把尺：「可重算的失败先不建账，重跑即自愈；账只留给业务写必须落账的那类」。
     * 补扫直接满足那条尺，而且比账多做一件事：它**真的重试**，账只是记录。
     *
     * <p>候选口径见 `PortalCommentAiDao.selectNeverAttemptedIds`（`ai_analyze_time IS NULL` + 过了静默窗口）；
     * 🔴 失败**不盖章** ⇒ 下一轮还会被捞到（这就是自愈），只有终态（无正文）才盖章。
     * 排队走既有的 `submit()` ⇒ 复用那个有界池的背压：池满就是这轮没排上，评价仍留在候选集，⛔ 不另造队列。
     *
     * @param batch         一轮最多排几条（由调用方 {@code CommentAiSweepTask} 从配置读，⛔ 不放构造子：
     *                      那会打红五处手搓构造 {@code new CommentAiService(...)} 的既有测试 —— 批154 同形自伤）
     * @param quietPeriodMs "多旧算过期"：给 `afterCommit` 那条正常路径留余量，⛔ 不抢刚提交的评价
     * @param maxAttempts   批323 乙 · **重试封顶**（D82 注记）：PENDING 欠账 {@code attempts >= maxAttempts} 的评价
     *                      不再被补扫捞（<=0 = 不封顶）。⚠️ **未迁移库 fail-open**：失败账表不在（或探测失败）⇒
     *                      本参数被忽略、SQL 退回与批166 逐字相同的形状 —— 补扫不许因为"表还没有"整体失败。
     * @return 这一轮实际排进队列的条数（0 = 没有候选，或这功能没配 base-url）
     */
    public int requeueUnanalyzed(int batch, long quietPeriodMs, int maxAttempts) {
        if (restClient == null || batch <= 0) {
            // 没配 base-url = 这功能关着：⛔ 不许空跑打库、更不许把一堆评价刷成"试过但没结果"
            return 0;
        }
        java.util.Date before = new java.util.Date(System.currentTimeMillis() - quietPeriodMs);
        // 🔴 批323 乙：封顶只在**表在位**时生效（探表守卫照 `SmsCouponDiscountDao.countDiscountColumn` 先例）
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
     * 批323 乙 · 失败账表**在不在**（information_schema 探表，⛔ 不碰业务表 ⇒ 未迁移库上也能安全问）。
     * 表不在 / 探测自己炸 / 夹具没注入 ⇒ 一律 false ⇒ 调用方 fail-open（退回不封顶，与今天逐字同）。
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
     * 批170 · 通知 mall-ai 让某商品的 A5 摘要缓存立即作废（{@code POST /analysis/summary/invalidate}）。
     *
     * <p>🔴 只做**旁账**：整段包 try，任何异常（连不上 / 非 2xx / 超时）只落一行 warn。
     * 理由与批166 的盖章同族 —— 分析已经成功、六列已经写回，这时候摘要过期失败**不能**把这条链变成失败；
     * 最坏结果是摘要在 TTL（1 h）后自然过期，那是一个可接受的降级，不是一次事故。
     *
     * <p>⚠️ 早退那一行是**字面守卫**（不是判据能观察到的行为）：删掉它的话，功能关着时每条评价都会
     * 白抛一次 NPE 再被 catch 吞掉 —— 结果一样，但日志被刷脏、且每次都白跑一趟异常路径。
     * 判据钉的是「这一行在 try 之前存在」，理由写在 {@code CommentAiSummaryInvalidateTest} 里（同 §57 那条「结构上测不出就只能退字面守卫」的口径）。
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
        } catch (Exception e) {  // noqa: 作废失败只记日志，⛔ 不许冒到已经成功的分析结果上
            LOGGER.warn("product_id={} 摘要缓存作废失败（摘要会等 TTL 自然过期）：{}", productId, e.getClass().getSimpleName());
        }
    }

    /** 取一条评价 → 调分析口 → 写回。任何失败都只落日志与 metric。 */
    AnalyzeOutcome analyzeOne(Long commentId, String attemptedAction) {
        // 批201 · 「分析已经成功」这个事实一旦成立，后面任何副作用（聚合重算 / 摘要作废）再抛都**不许**重开失败账
        //   —— 否则同一条评价会同时留下一行 RESOLVED 与一行新的 PENDING（本批 IT 当场抓到过一次）。
        boolean succeeded = false;
        try {
            PmsComment comment = commentAiDao.selectForAnalysis(commentId);
            if (comment == null || comment.getContent() == null || comment.getContent().isBlank()) {
                LOGGER.info("comment_id={} 取不到可分析的正文，跳过", commentId);
                // 🔴 批166：这一支是**终态**（正文不会自己长出来）⇒ 盖 `ai_analyze_time` 把它从"从没试过"里摘出去，
                //     否则补扫每一轮都会重新捞它、白打一次链路。⛔ 只盖时间不写五列 ⇒ 聚合口（要求
                //     `ai_aspects IS NOT NULL`）不会因此吃到空行；盖章本身失败也不许把分析链带崩（§副作用不许打断主流程）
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
                // 🔴 判据③：没分析成**不写**（六列保持 NULL），只留一行可对账的日志
                LOGGER.warn("comment_id={} 未分析成（reason={}）⇒ 不写回", commentId, data.path("reason").asText("?"));
                return new AnalyzeOutcome(false, data.path("reason").asText("?"), comment.getProductId());
            }
            int rows = commentAiDao.updateCommentAi(commentId,
                    data.path("sentiment").asText(""),
                    toAspectsJson(data.path("aspects")),
                    joinKeywords(data.path("keywords")),
                    data.path("quality").isInt() ? data.path("quality").asInt() : null,
                    // 批257 · 可疑面：🔴 只有 mall-ai 真给了字符串才写；缺字段 / 给 null / 给非文本 ⇒ **写 NULL**
                    //（= 这一项没判定）。⛔ 不许 `asText("")` 或兜 'normal'：那是每条评价都盖一个"正常"的结论。
                    data.path("suspicion").isTextual() ? data.path("suspicion").asText(null) : null,
                    data.path("model").asText(""));
            written.incrementAndGet();
            // 批200 · 分析成功 ⇒ 把这条评价名下所有 PENDING 销账（标 RESOLVED，行不删；旁账，自包 try）
            resolveAnalysisFailure(commentId);
            succeeded = true;
            LOGGER.info("comment_id={} 分析已回写（rows={} sentiment={} aspects={} keywords={}）",
                    commentId, rows, data.path("sentiment").asText(""), data.path("aspects").size(),
                    data.path("keywords").size());
            if (comment.getProductId() != null) {
                recomputeAspects(comment.getProductId());
                // 批170 · 结论变了 ⇒ 该商品的 A5 摘要必须立即过期（⛔ 不许让摘要停在旧结论上直到 TTL）。
                //         这是**旁账**：失败只记日志，⛔ 不许把已经成功的分析带回失败（AGENTS「副作用不许打断主流程」，
                //         与批166 那格终态盖章同一处置）。调用点在 productId 非空的分支内 ⇒ 这里不需要再造一个 null 守卫。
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
        } catch (Exception e) {  // noqa: 连不上/超时/形状不对都不许回到业务线程
            // 🔴 2026-09-29 现证：原来只记最外层类名（`MyBatisSystemException`）⇒ 一线分不出是 SQL 语法、
            //    JSON 列、还是 MyBatis 的空参数（JdbcType OTHER）问题 —— 与 AiSearchService 那处同一教训。
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            LOGGER.warn("comment_id={} 分析失败（{}/{}: {}）⇒ 不写回", commentId,
                    e.getClass().getSimpleName(), root.getClass().getSimpleName(), truncate(root.getMessage()));
            // 批200 · 分两支：连不上/超时/形状不对 = transport；回写六列自己抛（SQL 等）= task_error
            String reason = (e instanceof org.springframework.web.client.RestClientException) ? "transport" : "task_error";
            if (!succeeded) {
                recordAnalysisFailure(commentId, null, reason, attemptedAction,
                        e.getClass().getSimpleName() + "/" + root.getClass().getSimpleName() + ": " + truncate(root.getMessage()));
            }
            return new AnalyzeOutcome(false, e.getClass().getSimpleName(), null);
        }
    }

    /**
     * 商品维度的 pros/cons 聚合：**按商品重算**（判据⑤）。
     *
     * <p>重算而不是累加的理由：同一条评价可以被重复分析（改正文后重跑），累加会把同一票算两遍；
     * 重算的输入永远是"该商品当前全部已分析行"，天然幂等。
     *
     * <p>🔴 **批133：同商品的临界区必须串行**（这条从"已知边界"升成"已修"）。原来那段
     * 「两个线程同时分析同一商品的两条评价 ⇒ 期间读到的计数可能偏小；下一次任意一条该商品
     * 评价被分析时会自动纠正」的**后半句是错的**：偏小不是"期间"状态，而是**永久**状态 ——
     * 谁最后写谁赢，而后写者可能拿着前者提交之前的旧读视图（这段是逐条 upsert、整段无事务）。
     * 而"再来一条才会纠"在 dev 里很可能永远不来。触发面也不止线程池：
     * {@link #reanalyze(Long)} 走的是 **HTTP 请求线程**（`InternalCommentController`），
     * 与池里那条（core=1/**max=2**）天然可以并发 ⇒ 运维点一次"重分析"就能撞上。
     *
     * <p>⛔ 不加分布式锁：本机 portal 是单进程（云机上跑的是中间件，不是 JVM），
     * 条带锁覆盖的就是全部真实并发；要跨实例得换 DB 侧（`SELECT … FOR UPDATE` 或把重算包进事务），
     * 那是另一批、另一套判据。条带数固定 64 ⇒ 不同商品**照常并行**（判据② 钉这一格，
     * 否则"上一把全局大锁"这种过度修法也能变异存活）。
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
        Map<String, int[]> counts = new HashMap<>();   // aspect -> [positive, negative, sample]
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

    private String truncate(String text) {
        if (text == null) {
            return "null";
        }
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    private String toAspectsJson(JsonNode aspects) {
        return aspects == null || !aspects.isArray() ? "[]" : aspects.toString();
    }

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

    /** 只用于判据：提交过几条、真正回写过几条。 */
    public long submittedCount() {
        return submitted.get();
    }

    public long writtenCount() {
        return written.get();
    }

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
        // 批216 · 纸面 §5 的 `shutdown` 那一支：停机时**还没开始跑就被丢**的那些排队任务也要落账
        //   （`attempted_action` 传 null，与 `queue_full` 同口径 —— 那时还没判过该分析还是该跳过）。
        // ⚠️ 正在跑的那一枚是被打断的，它会走既有异常分支落 `task_error`，⛔ 不在这里改它的归因。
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
