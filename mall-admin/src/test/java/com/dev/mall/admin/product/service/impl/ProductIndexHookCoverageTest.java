package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证"修改会进入 ES 文档的字段"的写入口，必须登记一次单条索引同步。
 *
 * <p>不为每个方法各写一条用例的原因：挂钩点本身出错概率很低，真正的风险是边界不清——
 * 要么漏挂（后台标了首页推荐、前台按推荐排序却搜不到），要么把不含该字段的方法也挂一遍（空转）。
 * 所以本类同时验证三件事：<strong>该挂的挂了（前两案）</strong>、<strong>不该挂的确实没挂（第三案的反向验证）</strong>、
 * <strong>"该不该"这个判断的依据来自 mall-search 的取数 SQL 而不是凭记忆（第三案对文档字段的守卫）</strong>。
 *
 * <p>断言选行为验证而不是扫源码数方法体：本文件的类方法体靠数花括号切不开
 * （注释与字符串里的 <code>{</code> 会带偏计数，会把 {@code updateVerifyStatus} 切成 4531 字的"胖方法"），
 * 扫源码的检查等于永远通过、发现不了问题，因此宁可用 Mockito 直接验证调用。
 */
class ProductIndexHookCoverageTest {

    private static final List<Long> IDS = List.of(301L, 302L);

    @Mock
    private PmsProductMapper productMapper;
    @Mock
    private com.dev.mall.admin.product.dao.PmsProductDao productDao; // 软删入口现在会先查一次「在途已付款单」：缺这枚 mock 会在断言前先抛 NPE
    @Mock
    private ProductIndexSyncService productIndexSyncService;
    /** updateVerifyStatus 除了改商品还要写审核记录（见 {@code PmsProductServiceImpl}），不补这个 mock 会直接 NPE。 */
    @Mock
    private com.dev.mall.admin.product.dao.PmsProductVertifyRecordDao productVertifyRecordDao;

    @InjectMocks
    private PmsProductServiceImpl service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(productMapper.updateByExampleSelective(any(PmsProduct.class), any())).thenReturn(2);
    }

    @Test
    @DisplayName("`recommand_status` 在 ES 文档里 ⇒ 改它必须登记同步，且返回值原样透传（不被同步改写）")
    void recommendStatusWriteRegistersSync() {
        int count = service.updateRecommendStatus(IDS, 1);

        assertThat(count).as("受影响行数必须是 mapper 的读数，同步不掺进去").isEqualTo(2);
        ArgumentCaptor<List<Long>> captor = ArgumentCaptor.forClass(List.class);
        verify(productIndexSyncService).refreshAfterCommit(captor.capture());
        assertThat(captor.getValue()).containsExactly(301L, 302L);
    }

    @Test
    @DisplayName("`new_status` 同样在文档里 ⇒ 改它登记同步；两批 id 各挂各的，不共用一个列表")
    void newStatusWriteRegistersSync() {
        int count = service.updateNewStatus(IDS, 0);

        assertThat(count).isEqualTo(2);
        verify(productIndexSyncService).refreshAfterCommit(IDS);
    }

    @Test
    @DisplayName("阴性对照 + 依据：`verify_status` <strong>不在</strong> search 的取数 SQL 里 ⇒ 改审核状态不该挂同步（挂了就是空转占队列）")
    void verifyStatusIsDeliberatelyNotHookedBecauseTheDocumentDoesNotCarryIt() throws IOException {
        String sql = readSearchFetchSql();
        assertThat(sql).as("依据本身要可读：文档取的是这两个列").contains("p.new_status").contains("p.recommand_status");
        assertThat(sql).as("🔴 若将来把 verify_status 加进 ES 文档，这条会红 ⇒ 逼着回来补挂钩").doesNotContain("p.verify_status");

        service.updateVerifyStatus(IDS, 1, "it");
        verify(productIndexSyncService, never()).refreshAfterCommit(any(List.class));
    }

    @Test
    @DisplayName("已挂的两条老路径不许被本轮改动带掉（上下架与软删是批21 的在网判据）")
    void existingHooksSurviveThisBatch() {
        service.updatePublishStatus(IDS, 0);
        service.updateDeleteStatus(IDS, 1);

        verify(productIndexSyncService, org.mockito.Mockito.times(2)).refreshAfterCommit(IDS);
    }

    /** 读 mall-search 的取数 SQL：surefire 的工作目录可能是模块目录也可能是仓库根（同 {@code AdminItMiddleware.readSql}）。 */
    private static String readSearchFetchSql() throws IOException {
        for (Path candidate : List.of(
                Paths.get("..", "mall-search", "src", "main", "resources", "dao", "EsProductDao.xml"),
                Paths.get("mall-search", "src", "main", "resources", "dao", "EsProductDao.xml"))) {
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate, StandardCharsets.UTF_8);
            }
        }
        throw new IOException("找不到 mall-search 的 EsProductDao.xml —— 这条判据不许拿「没读到」当通过");
    }
}
