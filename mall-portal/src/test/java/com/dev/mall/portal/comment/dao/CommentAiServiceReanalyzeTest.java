package com.dev.mall.portal.comment.dao;

import com.dev.mall.portal.comment.service.CommentAiService;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.comment.dao.PortalCommentAiDao;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 重分析接口（{@code POST /internal/comment/{id}/reanalyze}）服务层行为的测试。
 *
 * <p>它复用与提交评论时相同的分析链：取评论 → 调模型分析 → 回写分析列 → 重算聚合。
 * 这里验证的核心约束是：分析失败或连不上模型时一行都不写库，
 * 由此能区分"还没分析过（分析列为 NULL）"和"分析完成但结果是中性"。
 *
 * <p>测试不发真实网络请求：base-url 指向必然连不上的环回端口，只走"连接被拒"这一条失败路径。
 */
class CommentAiServiceReanalyzeTest {

    private static final String UNREACHABLE = "http://127.0.0.1:1";

    private static PmsComment comment(String content) {
        PmsComment c = new PmsComment();
        c.setId(7001L);
        c.setProductId(27L);
        c.setContent(content);
        c.setStar(5);
        return c;
    }

    @Test
    @DisplayName("没配 base-url ⇒ disabled，且 DAO 一次都不碰（功能未开不等于会去写）")
    void disabledWhenNotConfigured() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        CommentAiService service = new CommentAiService(dao, "", "", 1, 1, 1);

        CommentAiService.AnalyzeOutcome outcome = service.reanalyze(7001L);

        assertThat(outcome.analyzed()).isFalse();
        assertThat(outcome.reason()).isEqualTo("disabled");
        Mockito.verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("模型口连不上 ⇒ analyzed=false 且 updateCommentAi 零调用（判据③ 同步版）")
    void unreachableModelWritesNothing() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("物流很快，包装完好"));
        CommentAiService service = new CommentAiService(dao, UNREACHABLE, "tok", 1, 1, 1);

        CommentAiService.AnalyzeOutcome outcome = service.reanalyze(7001L);

        assertThat(outcome.analyzed()).isFalse();
        assertThat(outcome.reason()).isNotBlank();
        Mockito.verify(dao).selectForAnalysis(7001L);                       // 先确认取数这步真的执行了，否则后面的"没写库"可能是空跑
        Mockito.verify(dao, Mockito.never()).updateCommentAi(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
        Mockito.verify(dao, Mockito.never()).upsertAspectCount(Mockito.any(), Mockito.any(),
                Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt());
    }

    @Test
    @DisplayName("正文为空 ⇒ no-content，且根本不发那一次 HTTP（也不写库）")
    void blankContentShortCircuits() {
        PortalCommentAiDao dao = Mockito.mock(PortalCommentAiDao.class);
        Mockito.when(dao.selectForAnalysis(7001L)).thenReturn(comment("   "));
        CommentAiService service = new CommentAiService(dao, UNREACHABLE, "tok", 1, 1, 1);

        CommentAiService.AnalyzeOutcome outcome = service.reanalyze(7001L);

        assertThat(outcome.analyzed()).isFalse();
        assertThat(outcome.reason()).isEqualTo("no-content");
        assertThat(outcome.productId()).isEqualTo(27L);
        Mockito.verify(dao, Mockito.never()).updateCommentAi(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
    }
}
