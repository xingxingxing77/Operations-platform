package com.dev.mall.portal.service;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.dao.PortalCommentAiDao;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 重分析口（{@code POST /internal/comment/{id}/reanalyze}）服务侧的两条口径。
 *
 * <p>它复用提交触发的同一条链（取数 → 调分析口 → 回写六列 → 重算聚合），所以这里断的就是 A5 判据③ 在
 * **同步入口**上的那一半：**没分析成 / 连不上 ⇒ 一行都不写**，"六列是 NULL"和"分析结果是中性"必须能分开。
 * ⛔ 不引网络：base-url 指一个必然连不上的环回端口，只借"连接被拒"这一路。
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
        Mockito.verify(dao).selectForAnalysis(7001L);                       // 阳性对照：真的走到了取数这一步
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
