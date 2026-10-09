package com.dev.mall.portal.service;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.component.CommentAiSweepTask;
import com.dev.mall.portal.dao.PortalCommentAiDao;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 批166 · 评价 AI 分析**自愈补扫**的判据（A 档零服务）。
 *
 * <p>要钉的是一条分档：**「从没试过」＝留在候选集里会被重试；「试过但没结果」＝终态，不再重试**。
 * 用的就是 {@code PmsCommentWithAi.java:16-17} 已经写下的那两列语义 ⇒ ⛔ 不建失败账表
 * （那件事的纸面单在 {@code docs/backend/comment-ai-fail-log-change-order.md}，用户 10-01 的
 * {@code D77} 已给过尺：可重算的失败先不建账、重跑即自愈 —— 补扫比账还多做一件事：它真的重试）。
 *
 * <p>⛔ 不引网络：base-url 指必然连不上的环回端口，只借"连接被拒"这一路（同 {@code CommentAiServiceReanalyzeTest}）。
 */
class CommentAiSweepTest {

    private static final String UNREACHABLE = "http://127.0.0.1:1";

    private static PmsComment comment(String content) {
        PmsComment c = new PmsComment();
        c.setId(7001L);
        c.setProductId(27L);
        c.setContent(content);
        c.setStar(5);
        return c;
    }

    private static CommentAiService serviceOn(PortalCommentAiDao dao) {
        return new CommentAiService(dao, UNREACHABLE, "tok", 1, 1, 200);
    }

    @Test
    @DisplayName("批166 判据①：正文为空是终态 ⇒ 盖 ai_analyze_time（markAttempt），但⛔ 一个字的分析结果都不写")
    void blankContentIsStampedAsTerminal() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("   "));

        CommentAiService.AnalyzeOutcome outcome = serviceOn(dao).reanalyze(7001L);

        assertThat(outcome.reason()).isEqualTo("no-content");
        Mockito.verify(dao).markAttempt(7001L);
        Mockito.verify(dao, Mockito.never()).updateCommentAi(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("批166 判据②：连不上是**可重试** ⇒ ⛔ 不盖章（留在候选集里，下一轮补扫会再捞它）")
    void transientFailureStaysRetryable() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("物流很快，包装完好"));

        CommentAiService.AnalyzeOutcome outcome = serviceOn(dao).reanalyze(7001L);

        assertThat(outcome.analyzed()).isFalse();
        Mockito.verify(dao, Mockito.never()).markAttempt(Mockito.any());
        Mockito.verify(dao, Mockito.never()).updateCommentAi(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("批166 判据③：补扫按传入的静默窗口与上限取候选，且取到的每一条都排进队列（返回值＝排队数）")
    void sweepTakesCandidatesAndQueuesEachOne() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt()))
                .thenReturn(List.of(11L, 12L, 13L));
        Mockito.when(dao.selectForAnalysis(Mockito.any())).thenReturn(null); // 异步那趟走最短路径，⛔ 不在这里断
        long before = System.currentTimeMillis();
        CommentAiService service = serviceOn(dao);
        long submittedBefore = service.submittedCount();

        int queued = service.requeueUnanalyzed(20, 300_000L);

        ArgumentCaptor<Date> cutoff = ArgumentCaptor.forClass(Date.class);
        ArgumentCaptor<Integer> limit = ArgumentCaptor.forClass(Integer.class);
        Mockito.verify(dao).selectNeverAttemptedIds(cutoff.capture(), limit.capture());
        assertThat(limit.getValue()).isEqualTo(20);
        // 窗口口径：候选必须是"早于 now - quietPeriod"的 ⇒ 截点落在 [before-300s, now-300s] 这一小段里
        assertThat(cutoff.getValue().getTime())
                .isBetween(before - 300_000L - 5_000L, System.currentTimeMillis() - 300_000L + 5_000L);
        assertThat(queued).isEqualTo(3);
        // 🔴 阳性对照（批166 变异 M8 现证缺它时这条恒真）：返回值 =3 只证明"数了候选"，不证明"排了队"
        //     ⇒ 排对数进既有有界池要另有一格读数（那才是 `submit()` 真发生了的证据）
        assertThat(service.submittedCount() - submittedBefore).isEqualTo(3L);
    }

    @Test
    @DisplayName("批166 判据④：功能没开（没配 base-url）⇒ 补扫零动作，⛔ 连候选都不查（不许空跑打库）")
    void disabledSweepTouchesNothing() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        CommentAiService off = new CommentAiService(dao, "", "", 1, 1, 200);

        assertThat(off.requeueUnanalyzed(20, 300_000L)).isZero();
        Mockito.verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("批166 判据⑤：batch ≤ 0 是止损位 ⇒ 同样零动作（配错了不许继续打库）")
    void nonPositiveBatchShortCircuits() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);

        assertThat(serviceOn(dao).requeueUnanalyzed(0, 300_000L)).isZero();
        Mockito.verify(dao, Mockito.never()).selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt());
    }

    @Test
    @DisplayName("批166 判据⑥：盖章这一步自己炸了不许把分析链带崩（旁账⛔ 打断主流程）")
    void stampFailureDoesNotBreakTheAnalysisPath() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("   "));
        Mockito.when(dao.markAttempt(7001L)).thenThrow(new IllegalStateException("SQL 炸了"));

        assertThatCode(() -> {
            CommentAiService.AnalyzeOutcome outcome = serviceOn(dao).reanalyze(7001L);
            assertThat(outcome.reason()).isEqualTo("no-content");
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("批166 判据⑦：定时器那道开关与兜底 —— 关掉 ⇒ 一次都不叫；叫了炸了 ⇒ 不许把调度线程带崩")
    void taskGuardAndSwallowing() {
        CommentAiService service = Mockito.mock(CommentAiService.class);
        new CommentAiSweepTask(service, false, 20, 300_000L).sweep();
        Mockito.verifyNoInteractions(service);

        Mockito.doThrow(new RuntimeException("候选查询炸了")).when(service).requeueUnanalyzed(20, 300_000L);
        CommentAiSweepTask on = new CommentAiSweepTask(service, true, 20, 300_000L);
        assertThatCode(on::sweep).doesNotThrowAnyException();
        Mockito.verify(service).requeueUnanalyzed(20, 300_000L);
    }
}
