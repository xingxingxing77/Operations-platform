package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.PortalCommentAiDao;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批167 · 把批166 **欠的那一格**补上：补扫的候选 SQL 与终态盖章 SQL 的**语义本身**（真 MySQL + 真 mapper）。
 *
 * <p>批166 那七条判据用的是 mock DAO ⇒ 它们钉的是「Java 侧怎么调」，⛔ 一条都没钉到 SQL：
 * 「盖章只盖还没盖过的行」「隐藏的评价不进候选」「静默窗口真的在挡」「LIMIT 与 id 升序都在生效」——
 * 这四条写在 {@code PortalCommentAiDao.xml}（盖章 :34-39，候选 :46-54——本批删掉一句冗余 SQL 并补了注释，
 * 所以行号比批166 台账里那句 {@code :43-52} 往后挪了），只有真库能测。本类就是那一条网。
 *
 * <p>🔴 夹具依赖 <b>T-54 那六列</b>（已挂进 {@link MallMysqlContainer#SCHEMA_SCRIPTS}）：容器库原本没有
 * {@code ai_analyze_time} ⇒ 改前那条 SQL 在 IT 档**根本执行不了**（Unknown column），这本身就是"没测到"的铁证。
 *
 * <p>纪律：每条「被挡住」的断言都配一条**反向阳性对照**（把那个属性改回去，它必须重新出现在候选集里），
 * 否则表达式写反、或者那行压根因为别的条件被排除，读数一样是"不在候选集"（本仓 §54 那族）。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class CommentAiSweepSqlIT {

    private static final long PRODUCT = 27L;
    /** 956 段：本类专用，⛔ 不碰 997 段（{@code PortalReadEndpointsIT} 的评价夹具）与种子 1~4（那是现库读数的一手证据）。 */
    private static final long NEVER = 956_001L;
    private static final long ANALYZED = 956_002L;
    private static final long HIDDEN = 956_003L;
    private static final long FRESH = 956_004L;
    private static final long NULL_CREATE_TIME = 956_005L;
    private static final long TERMINAL_STAMPED = 956_006L;
    private static final long ORDER_A = 956_007L;
    private static final long ORDER_B = 956_008L;
    /** 批323 乙 · 重试封顶三行：K=5 欠账（该挡）/ K−1=4 欠账（边界，不挡）/ attempts=9 但 RESOLVED（不是欠账，不挡）。 */
    private static final long COMMENT_K = 956_009L;
    private static final long COMMENT_K_MINUS = 956_010L;
    private static final long COMMENT_RESOLVED = 956_011L;
    private static final String ANALYZED_AT = "2026-01-02 03:04:05";

    private static final List<Long> ALL = List.of(NEVER, ANALYZED, HIDDEN, FRESH, NULL_CREATE_TIME,
            TERMINAL_STAMPED, ORDER_A, ORDER_B, COMMENT_K, COMMENT_K_MINUS, COMMENT_RESOLVED);

    @Autowired
    private PortalCommentAiDao commentAiDao;

    /** 静默窗口"已经过了"的那个截点：取未来一天 ⇒ 除 NULL create_time 外本类夹具全都该进候选（除属性挡着的那几行）。 */
    private static Date wideCutoff() {
        return new Date(System.currentTimeMillis() + 86_400_000L);
    }

    private Set<Long> candidates(Date before, int limit) {
        List<Long> ids = commentAiDao.selectNeverAttemptedIds(before, limit, null);
        return ids.stream().collect(Collectors.toSet());
    }

    /** 批323 乙 · 封顶档（maxAttempts 非空 ⇒ 候选 SQL 里追加 NOT EXISTS 子查询）。 */
    private Set<Long> candidatesCapped(Date before, int limit, int maxAttempts) {
        List<Long> ids = commentAiDao.selectNeverAttemptedIds(before, limit, maxAttempts);
        return ids.stream().collect(Collectors.toSet());
    }

    /**
     * 🔴 批167 现证的夹具口径（改前用 DB 的 {@code NOW()} 被判据④打红，红得对——但错在夹具不在产品）：
     * 生产写 {@code pms_comment.create_time} 走的是 Java 侧时间（{@code OmsPortalCommentServiceImpl.java:69} 的
     * {@code comment.setCreateTime(new Date())}），而补扫的截点也是 Java 侧 {@code Date} ⇒ **两边同一个钟才谈得上"窗口"**。
     * 容器里的 MySQL 时区是 UTC、JVM 是 +08 ⇒ 拿 {@code NOW()} 灌的"刚提交"行在库里看起来已经老了 8 小时，
     * 秒级 margin 的判据会假红；反过来若真库也是这个错位，那"SQL 写的时间"与"Java 写的时间"本来就差 8 小时
     * （记在日志里，不在本批处理）。⇒ 夹具一律用 Java 时钟。
     */
    private static String ts(long epochMillis) {
        return "'" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(epochMillis)) + "'";
    }

    private static String oldTs() {
        return ts(System.currentTimeMillis() - 2 * 86_400_000L);
    }

    private static String insert(Long id, int showStatus, String createTimeSql, String analyzeTimeSql) {
        return "INSERT INTO pms_comment (id, product_id, member_nick_name, product_name, star, create_time,"
                + " show_status, collect_couont, read_count, replay_count, content, ai_analyze_time)"
                + " VALUES (" + id + ", " + PRODUCT + ", 'it_b167', 'IT b167 product', 5,"
                + " " + createTimeSql + ", " + showStatus + ", 0, 0, 0, 'it b167 content " + id + "',"
                + " " + analyzeTimeSql + ")";
    }

    /** 批323 乙 · 失败账夹具行（列齐 NOT NULL：fail_reason 必填；replay_time 只对 RESOLVED 有意义，此处无关）。 */
    private static String insertFailRow(long commentId, int attempts, String status) {
        return "INSERT INTO pms_comment_ai_fail_log (comment_id, product_id, fail_reason, attempts, status)"
                + " VALUES (" + commentId + ", " + PRODUCT + ", 'transport', " + attempts + ", '" + status + "')";
    }

    @BeforeEach
    void seedComments() {
        removeFixtures();
        MallMysqlContainer.update(
                insert(NEVER, 1, oldTs(), "NULL"),
                insert(ANALYZED, 1, oldTs(), "'" + ANALYZED_AT + "'"),
                insert(HIDDEN, 0, oldTs(), "NULL"),
                insert(FRESH, 1, ts(System.currentTimeMillis()), "NULL"),
                insert(NULL_CREATE_TIME, 1, "NULL", "NULL"),
                insert(TERMINAL_STAMPED, 1, oldTs(), ts(System.currentTimeMillis())),
                insert(ORDER_A, 1, oldTs(), "NULL"),
                insert(ORDER_B, 1, oldTs(), "NULL"),
                insert(COMMENT_K, 1, oldTs(), "NULL"),
                insert(COMMENT_K_MINUS, 1, oldTs(), "NULL"),
                insert(COMMENT_RESOLVED, 1, oldTs(), "NULL"),
                insertFailRow(COMMENT_K, 5, "PENDING"),
                insertFailRow(COMMENT_K_MINUS, 4, "PENDING"),
                insertFailRow(COMMENT_RESOLVED, 9, "RESOLVED"));
        // 夹具自证：十一行都在库里（少一行 ⇒ 后面每条"不在候选集"都可能只是因为这行没插进去）
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM pms_comment WHERE id IN (" + inList() + ")")).isEqualTo(11L);
        // 🔴 阳性对照（§54 同族）：夹具库必须**真有**那六列，否则本类测的是一条压根跑不动的 SQL
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'pms_comment' AND COLUMN_NAME = 'ai_analyze_time'")).isEqualTo(1L);
        // 🔴 批323 乙：封顶子查询要引 `pms_comment_ai_fail_log` ⇒ 夹具库必须有这张表（批200 已挂脚本），
        //    否则封顶档测的是一条连跑都跑不起来的 SQL。
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'pms_comment_ai_fail_log'")).isEqualTo(1L);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM pms_comment_ai_fail_log WHERE comment_id IN ("
                        + COMMENT_K + "," + COMMENT_K_MINUS + "," + COMMENT_RESOLVED + ")")).isEqualTo(3L);
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM pms_comment_ai_fail_log WHERE comment_id IN (" + inList() + ")",
                "DELETE FROM pms_comment WHERE id IN (" + inList() + ")");
    }

    private static String inList() {
        return ALL.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    @Test
    @DisplayName("批167 判据①：盖章只作用在「还没盖过」的行 —— 返回 1、时间非空，且⛔ 五列一个都不写")
    void stampOnlyTouchesRowsNeverStampedAndWritesOnlyTheTimestamp() {
        assertThat(commentAiDao.markAttempt(NEVER)).isEqualTo(1);

        String stamped = MallMysqlContainer.scalarString(
                "SELECT DATE_FORMAT(ai_analyze_time, '%Y') FROM pms_comment WHERE id = " + NEVER);
        assertThat(stamped).as("盖完章时间列必须有值").isNotNull();
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM pms_comment WHERE id = " + NEVER
                + " AND (ai_sentiment IS NOT NULL OR ai_aspects IS NOT NULL OR ai_keywords IS NOT NULL"
                + " OR ai_quality IS NOT NULL OR ai_model IS NOT NULL)")).as("⛔ 不许写结论五列").isZero();
        // 重复盖章 = 零作用（幂等：`AND ai_analyze_time IS NULL` 那一半）
        assertThat(commentAiDao.markAttempt(NEVER)).isZero();
    }

    @Test
    @DisplayName("批167 判据②：已分析过的行**绝不被覆盖** —— markAttempt 返回 0 且时间逐字等于改前那个字面量")
    void stampNeverOverwritesAnExistingAnalyzeTime() {
        String before = MallMysqlContainer.scalarString(
                "SELECT DATE_FORMAT(ai_analyze_time, '%Y-%m-%d %H:%i:%s') FROM pms_comment WHERE id = " + ANALYZED);
        assertThat(before).as("夹具没插对（期望 " + ANALYZED_AT + "）").isEqualTo(ANALYZED_AT);

        assertThat(commentAiDao.markAttempt(ANALYZED)).as("改前已经盖过 ⇒ 不该动它").isZero();

        assertThat(MallMysqlContainer.scalarString("SELECT DATE_FORMAT(ai_analyze_time, '%Y-%m-%d %H:%i:%s')"
                + " FROM pms_comment WHERE id = " + ANALYZED)).as("时间必须逐字不变").isEqualTo(before);
    }

    @Test
    @DisplayName("批167 判据③：show_status=0 不进候选 —— 反向对照：把它改成 1 就必须出现（证明是这一条在挡）")
    void hiddenCommentIsExcludedAndReappearsWhenShown() {
        assertThat(candidates(wideCutoff(), 99)).doesNotContain(HIDDEN);

        MallMysqlContainer.update("UPDATE pms_comment SET show_status = 1 WHERE id = " + HIDDEN);
        assertThat(candidates(wideCutoff(), 99)).as("正向对照：只改 show_status 就该进候选")
                .contains(HIDDEN);
    }

    @Test
    @DisplayName("批167 判据④：静默窗口真的在挡 —— 截点在 create_time 之前 ⇒ 不进；截点推到未来 ⇒ 必须进")
    void freshCommentWaitsUntilTheQuietWindowPasses() {
        Date nowMinusOneMinute = new Date(System.currentTimeMillis() - 60_000L);
        assertThat(candidates(nowMinusOneMinute, 99)).as("NOW() 提交的评价还没过窗口").doesNotContain(FRESH);

        // 同一行、同一条件、只把截点推到未来 ⇒ 它必须出现（否则上一条"不在候选集"可以是因为任何别的条件）
        assertThat(candidates(wideCutoff(), 99)).as("截点推过 create_time 就该进候选").contains(FRESH);
    }

    @Test
    @DisplayName("批167 判据⑤：create_time 为 NULL 的行不进候选（由 NULL 比较语义挡，⛔ 不是靠显式 IS NOT NULL）—— 补上时间就进")
    void nullCreateTimeRowIsExcludedUntilItHasATime() {
        // 🔴 变异 X4（摘掉 SQL 里那句 `AND create_time IS NOT NULL`）当时**存活** ⇒ 证明那句是冗余，已删（批167）；
        //     这一条现在钉的是 `NULL < #{before}` 的语义本身，反向对照保证"这行确实只因为没时间才被挡"。
        assertThat(candidates(wideCutoff(), 99)).doesNotContain(NULL_CREATE_TIME);

        MallMysqlContainer.update("UPDATE pms_comment SET create_time = " + oldTs()
                + " WHERE id = " + NULL_CREATE_TIME);
        assertThat(candidates(wideCutoff(), 99)).as("正向对照：只是没有 create_time 才被挡").contains(NULL_CREATE_TIME);
    }

    @Test
    @DisplayName("批167 判据⑥：终态盖章确实把行摘出候选集（批166 那半设计的全部意义）—— 抹掉章就回来")
    void stampedTerminalRowLeavesTheCandidateSet() {
        assertThat(candidates(wideCutoff(), 99)).as("已盖章（正文取不到）不该被反复重捞").doesNotContain(TERMINAL_STAMPED);
        assertThat(candidates(wideCutoff(), 99)).contains(NEVER).as("同形状的对照行必须在");

        MallMysqlContainer.update("UPDATE pms_comment SET ai_analyze_time = NULL WHERE id = " + TERMINAL_STAMPED);
        assertThat(candidates(wideCutoff(), 99)).as("回到「从没试过」就该重新进候选").contains(TERMINAL_STAMPED);
    }

    @Test
    @DisplayName("批167 判据⑦：LIMIT 与 id 升序都在生效（单轮上限 + 老账先补）")
    void limitAndAscendingOrderAreBothReal() {
        List<Long> full = commentAiDao.selectNeverAttemptedIds(wideCutoff(), 99, null);
        assertThat(full).as("夹具至少铺得出 4 条候选（阳性对照：不许靠「零候选」蒙过 LIMIT）")
                .contains(NEVER, FRESH, ORDER_A, ORDER_B);
        assertThat(full).isSortedAccordingTo(Long::compareTo);

        List<Long> capped = commentAiDao.selectNeverAttemptedIds(wideCutoff(), 2, null);
        assertThat(capped).hasSize(2);
        assertThat(capped).isEqualTo(full.subList(0, 2));
    }

    @Test
    @DisplayName("批323 判据⑧（乙）：重试封顶 —— PENDING attempts≥K 不选中 / K−1 边界选中 / RESOLVED 不算欠账 / 无账选中")
    void retryCapExcludesOnlyPendingDebtsAtOrAboveK() {
        // 无封顶档（null）= 与批166 逐字同形：三行全在候选里（含 attempts=5 那行）—— 这就是 fail-open 的那条路
        assertThat(candidates(wideCutoff(), 99)).as("无封顶档必须与批166 同形（attempts=5 也在）")
                .contains(COMMENT_K, COMMENT_K_MINUS, COMMENT_RESOLVED);

        Set<Long> capped = candidatesCapped(wideCutoff(), 99, 5);
        assertThat(capped).as("attempts=5（=K）的 PENDING 欠账不再被捞").doesNotContain(COMMENT_K);
        assertThat(capped).as("attempts=4（=K−1）边界必须仍然在").contains(COMMENT_K_MINUS);
        assertThat(capped).as("RESOLVED 行不算欠账（只有 PENDING 参与封顶判定）").contains(COMMENT_RESOLVED);
        assertThat(capped).as("无账的评价照旧进候选（阳性对照）").contains(NEVER);

        // 🔴 两条反向对照（§54 同族）：① 把 K 提到 6 ⇒ attempts=5 那行必须重新出现（挡它的是 K 本身）；
        //    ② 把那行 attempts 降到 4 ⇒ K=5 下也回来（挡它的是 attempts 这一个轴）。
        assertThat(candidatesCapped(wideCutoff(), 99, 6)).as("K=6 时 attempts=5 不再越线").contains(COMMENT_K);
        MallMysqlContainer.update("UPDATE pms_comment_ai_fail_log SET attempts = 4 WHERE comment_id = " + COMMENT_K);
        assertThat(candidatesCapped(wideCutoff(), 99, 5)).as("attempts 降到 K−1 就该回来").contains(COMMENT_K);
    }
}
