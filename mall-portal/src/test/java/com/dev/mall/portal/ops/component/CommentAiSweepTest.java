package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.comment.service.CommentAiService;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.ops.component.CommentAiSweepTask;
import com.dev.mall.portal.comment.dao.CommentAiFailLogDao;
import com.dev.mall.portal.comment.dao.PortalCommentAiDao;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 评价 AI 分析「自愈补扫」行为的单元测试（纯 Mockito，不起任何真实服务）。
 *
 * <p>要验证的核心分档：**「从没尝试分析过」的评价留在候选集里，会被补扫再次重试；
 * 「尝试过但没得出结论」是终态，不再重试**。语义依据 {@code PmsCommentWithAi} 已有的两列定义
 * （{@code aiAnalyzeTime} 为 null 表示从未分析过；时间非空但 {@code aiSentiment} 为 null 表示分析过但没结果），
 * 因此不需要另建失败记录表 —— 可重算的失败靠重跑自愈，补扫就是那个重跑动作。
 *
 * <p>不依赖网络：AI base-url 指向必然连不上的环回端口，只借用「连接被拒」这条失败路径
 * （与 {@code CommentAiServiceReanalyzeTest} 同一手法）。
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
        Mockito.when(dao.selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), Mockito.any()))
                .thenReturn(List.of(11L, 12L, 13L));
        Mockito.when(dao.selectForAnalysis(Mockito.any())).thenReturn(null); // 异步分析那趟走最短路径，这条测试不断言它
        long before = System.currentTimeMillis();
        CommentAiService service = serviceOn(dao);
        long submittedBefore = service.submittedCount();

        int queued = service.requeueUnanalyzed(20, 300_000L, 5);

        ArgumentCaptor<Date> cutoff = ArgumentCaptor.forClass(Date.class);
        ArgumentCaptor<Integer> limit = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> cap = ArgumentCaptor.forClass(Integer.class);
        Mockito.verify(dao).selectNeverAttemptedIds(cutoff.capture(), limit.capture(), cap.capture());
        assertThat(limit.getValue()).isEqualTo(20);
        // 夹具没注入失败账 dao，服务应 fail-open（封顶参数为 null）；后面的 fail-open 用例对这一行为有显式断言
        assertThat(cap.getValue()).isNull();
        // 窗口规则：候选必须是"早于 now - quietPeriod"的评价 ⇒ 截点应落在 [before-300s, now-300s] 这一小段里
        assertThat(cutoff.getValue().getTime())
                .isBetween(before - 300_000L - 5_000L, System.currentTimeMillis() - 300_000L + 5_000L);
        assertThat(queued).isEqualTo(3);
        // 返回值 =3 只证明"数了候选"，不证明"排了队"：再核对提交计数确实 +3，
        // 才能证明任务真的被 submit 进了既有有界线程池
        assertThat(service.submittedCount() - submittedBefore).isEqualTo(3L);
    }

    @Test
    @DisplayName("批166 判据④：功能没开（没配 base-url）⇒ 补扫零动作，⛔ 连候选都不查（不许空跑打库）")
    void disabledSweepTouchesNothing() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        CommentAiService off = new CommentAiService(dao, "", "", 1, 1, 200);

        assertThat(off.requeueUnanalyzed(20, 300_000L, 5)).isZero();
        Mockito.verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("批166 判据⑤：batch ≤ 0 是止损位 ⇒ 同样零动作（配错了不许继续打库）")
    void nonPositiveBatchShortCircuits() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);

        assertThat(serviceOn(dao).requeueUnanalyzed(0, 300_000L, 5)).isZero();
        Mockito.verify(dao, Mockito.never()).selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), Mockito.any());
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
        new CommentAiSweepTask(service, false, 20, 300_000L, 5).sweep();
        Mockito.verifyNoInteractions(service);

        Mockito.doThrow(new RuntimeException("候选查询炸了")).when(service).requeueUnanalyzed(20, 300_000L, 5);
        CommentAiSweepTask on = new CommentAiSweepTask(service, true, 20, 300_000L, 5);
        assertThatCode(on::sweep).doesNotThrowAnyException();
        Mockito.verify(service).requeueUnanalyzed(20, 300_000L, 5);
    }

    // ————— 重试封顶与失败记录唯一键降级 ———————————————————————

    /** 生产装配走 @Autowired 字段注入（不走构造器）⇒ 这里用 ReflectionTestUtils 按同一路径注入，贴近生产行为。 */
    private static CommentAiService serviceWithFailLog(PortalCommentAiDao dao, CommentAiFailLogDao failDao) {
        CommentAiService svc = serviceOn(dao);
        ReflectionTestUtils.setField(svc, "commentAiFailLogDao", failDao);
        return svc;
    }

    @Test
    @DisplayName("批323 判据⑧：表在位 ⇒ 封顶值原样传到 DAO（配置真的传下去 —— ⛔ 不是常量、不是摆设）")
    void capIsForwardedWhenFailLogTableExists() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        CommentAiFailLogDao failDao = Mockito.mock(CommentAiFailLogDao.class);
        Mockito.when(failDao.countFailLogTable()).thenReturn(1);
        Mockito.when(dao.selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), Mockito.any()))
                .thenReturn(List.of());

        serviceWithFailLog(dao, failDao).requeueUnanalyzed(20, 300_000L, 7);

        ArgumentCaptor<Integer> cap = ArgumentCaptor.forClass(Integer.class);
        Mockito.verify(dao).selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), cap.capture());
        // 传 7 就必须原样传到 7 —— 若把缺省 5 写死、或恒传某个常量，这条断言都会失败
        assertThat(cap.getValue()).isEqualTo(7);
    }

    @Test
    @DisplayName("批323 判据⑨：未迁移库 fail-open —— 表不在 / 探测炸 / 夹具没注入 ⇒ 一律不封顶（SQL 退回批166 形状）")
    void capFailsOpenWheneverTheTableIsNotProvenPresent() {
        // ① 表不在（探表返回 0）
        PortalCommentAiDao daoA = Mockito.mock(PortalCommentAiDao.class);
        CommentAiFailLogDao missing = Mockito.mock(CommentAiFailLogDao.class);
        Mockito.when(missing.countFailLogTable()).thenReturn(0);
        Mockito.when(daoA.selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), Mockito.any())).thenReturn(List.of());
        serviceWithFailLog(daoA, missing).requeueUnanalyzed(20, 300_000L, 5);

        // ② 探测自己抛异常（连接抖动）—— fail-open，不许把整轮补扫带崩
        PortalCommentAiDao daoB = Mockito.mock(PortalCommentAiDao.class);
        CommentAiFailLogDao broken = Mockito.mock(CommentAiFailLogDao.class);
        Mockito.when(broken.countFailLogTable()).thenThrow(new IllegalStateException("connection reset"));
        Mockito.when(daoB.selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), Mockito.any())).thenReturn(List.of());
        serviceWithFailLog(daoB, broken).requeueUnanalyzed(20, 300_000L, 5);

        // ③ 夹具没注入（字段为 null 的同一条路）
        PortalCommentAiDao daoC = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(daoC.selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), Mockito.any())).thenReturn(List.of());
        serviceOn(daoC).requeueUnanalyzed(20, 300_000L, 5);

        for (PortalCommentAiDao dao : List.of(daoA, daoB, daoC)) {
            ArgumentCaptor<Integer> cap = ArgumentCaptor.forClass(Integer.class);
            Mockito.verify(dao).selectNeverAttemptedIds(Mockito.any(), Mockito.anyInt(), cap.capture());
            assertThat(cap.getValue()).as("fail-open：封顶参数必须是 null").isNull();
        }
    }

    @Test
    @DisplayName("批323 判据⑩：insertFailure 撞唯一键（并发窗口）⇒ 降级回 bumpPending；⛔ 失败读数不许静默丢")
    void duplicateKeyOnInsertFallsBackToBumpPending() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        CommentAiFailLogDao failDao = Mockito.mock(CommentAiFailLogDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("物流很快，包装完好"));
        Mockito.when(failDao.bumpPending(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt()))
                .thenReturn(0);
        Mockito.when(failDao.insertFailure(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                        Mockito.any(), Mockito.anyInt()))
                .thenThrow(new DuplicateKeyException("uk_pending_comment 撞键"));

        assertThatCode(() -> serviceWithFailLog(dao, failDao).reanalyze(7001L)).doesNotThrowAnyException();

        // 若降级路径缺失，这条断言就会失败：那时 bumpPending 只被调 1 次，
        // 第二条链的失败计数会被外层 catch 静默吞掉
        Mockito.verify(failDao, Mockito.times(2)).bumpPending(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.anyInt());
    }
}
