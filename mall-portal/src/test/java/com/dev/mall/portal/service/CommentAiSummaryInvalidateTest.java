package com.dev.mall.portal.service;

import com.dev.mall.portal.dao.PortalCommentAiDao;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 批170 · portal「分析成功 → 让该商品的 A5 摘要过期」这一格的判据（A 档零服务）。
 *
 * <p>这一格的形状决定了三条判据必须长成什么样：它是**旁账**（不做新的业务写），
 * 而旁账最经典的两种死法是——① 排在业务写**之前**（那边还没成功，这边先动了，回滚后就是"摘要过期了但结论没写进去"）；
 * ② 忘了包异常（作废失败把已经成功的分析带回失败，AGENTS「副作用不许打断主流程」那条本仓踩过两次的坑）。
 * ①是**顺序**问题、②是**吞异常**问题，两者都能被机器咬住；第三个形状（没配 base-url 就早退）⚠️ 观察不到，
 * 所以退成字面守卫并在这里写明理由（同 `docs/testing.md` §57 那条「结构上测不出顺序时只能退字面守卫」的口径）。
 */
class CommentAiSummaryInvalidateTest {

    private static final String UNREACHABLE = "http://127.0.0.1:1";

    /** 被测源文件（顺序判据要读它）；路径取法与 {@code MallMysqlContainer.readSql} 同形：surefire 工作目录是模块目录。 */
    private static String serviceSource() throws IOException {
        String rel = "src/main/java/com/dev/mall/portal/service/CommentAiService.java";
        for (Path candidate : List.of(Paths.get(rel), Paths.get("..", "mall-portal", rel))) {
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate);
            }
        }
        throw new IOException("找不到 CommentAiService.java（surefire 的工作目录不是模块目录？）");
    }

    private static CommentAiService serviceOn(PortalCommentAiDao dao, String baseUrl) {
        return new CommentAiService(dao, baseUrl, "tok", 1, 1, 200);
    }

    @Test
    @DisplayName("批170 判据①：作废调用必须排在「回写 + 计数 + 聚合重算」之后（顺序锚点取相关行的 max，⛔ 只钉开头那一行）")
    void invalidationHappensOnlyAfterTheSuccessfulWriteBack() throws IOException {
        String src = serviceSource();
        int call = src.indexOf("invalidateSummary(comment.getProductId());");
        assertThat(call).as("调用点必须在源码里存在").isGreaterThan(0);

        // 🔴 顺序判据的锚点要取**最后一处**相关动作（只钉"动作开始"那行 ⇒ 把后半段挪到边界之后的变异会存活）
        int writeBack = src.indexOf("commentAiDao.updateCommentAi(commentId,");
        int counted = src.indexOf("written.incrementAndGet();");
        int recomputed = src.indexOf("recomputeAspects(comment.getProductId());");
        assertThat(List.of(writeBack, counted, recomputed))
                .as("三处相关动作都要在源码里找得到（找不到就说明被改的源码不是我读的那份）")
                .allSatisfy(idx -> assertThat(idx).isPositive());
        int lastPreceding = Math.max(writeBack, Math.max(counted, recomputed));

        assertThat(call).as("作废摘要必须发生在业务写全部完成之后（否则结论没落库、摘要先过期）").isGreaterThan(lastPreceding);
    }

    @Test
    @DisplayName("批170 判据②：mall-ai 连不上 ⇒ 作废只落日志，⛔ 不许把异常冒出来（旁账不许打断主流程）")
    void unreachableAiNeverEscalatesIntoAFailure() {
        CommentAiService service = serviceOn(org.mockito.Mockito.mock(PortalCommentAiDao.class), UNREACHABLE);

        assertThatCode(() -> service.invalidateSummary(27L)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("批170 判据③（字面守卫）：没配 base-url ⇒ 在 try **之前**就早退（这一条观察不到行为差异，理由见类注释）")
    void disabledClientReturnsBeforeTheTry() throws IOException {
        String src = serviceSource();
        int method = src.indexOf("void invalidateSummary(Long productId) {");
        assertThat(method).isGreaterThan(0);
        int guard = src.indexOf("if (restClient == null) {", method);
        int tryAt = src.indexOf("try {", method);
        assertThat(guard).as("早退守卫要在方法里找得到").isGreaterThan(0);
        assertThat(guard).as("守卫必须排在 try **之前**（在 try 里就等于没守卫，只是把 NPE 咽掉）").isLessThan(tryAt);

        // 阳性对照：这条**行为**判据同形状成立（未配置 ⇒ 不抛，也不可能有别的副作用）
        CommentAiService off = serviceOn(org.mockito.Mockito.mock(PortalCommentAiDao.class), "");
        assertThatCode(() -> off.invalidateSummary(27L)).doesNotThrowAnyException();
    }
}
