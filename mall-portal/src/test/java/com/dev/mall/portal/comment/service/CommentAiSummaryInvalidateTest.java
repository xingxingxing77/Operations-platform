package com.dev.mall.portal.comment.service;

import com.dev.mall.portal.comment.service.CommentAiService;

import com.dev.mall.portal.comment.dao.PortalCommentAiDao;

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
 * 验证「评价分析成功后让该商品的摘要失效」这一步的接线（纯单元测试，不需要任何中间件）。
 *
 * <p>摘要作废是主流程之外的旁路写，它有两种典型出错方式：排在业务写之前（那边还没成功这边先动，
 * 回滚后会留下「摘要已过期但分析结果没落库」的状态）；异常没有包住（作废失败会把已经成功的分析一起带失败）。
 * 前者断言源码里的调用顺序，后者断言不抛异常。
 *
 * <p>第三种出错方式（未配置 base-url 时提前返回）在运行期观察不到任何副作用，只能退化成读源码的字面守卫。
 */
class CommentAiSummaryInvalidateTest {

    private static final String UNREACHABLE = "http://127.0.0.1:1";

    /** 读取被测源文件（顺序断言直接检查源码里的调用次序）。surefire 的工作目录是模块目录，故兼容两种相对路径。 */
    private static String serviceSource() throws IOException {
        String rel = "src/main/java/com/dev/mall/portal/comment/service/CommentAiService.java";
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

        // 顺序锚点取三处相关动作里最靠后的一处：只钉「动作开始」那一行时，把后半段挪到边界之后的改法不会被发现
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

        // 正向对照：未配置 base-url 时同样不抛异常，也不会有任何副作用
        CommentAiService off = serviceOn(org.mockito.Mockito.mock(PortalCommentAiDao.class), "");
        assertThatCode(() -> off.invalidateSummary(27L)).doesNotThrowAnyException();
    }
}
