package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.dao.PmsBrandCountDao;
import com.dev.mall.admin.product.dto.PmsBrandCount;
import com.dev.mall.admin.product.service.impl.PmsBrandServiceImpl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 品牌计数接口（按品牌 id 批量统计商品数与评论数）的入参守卫测试。无容器：DAO 用 mock。
 *
 * <p>验证三件事：
 * ① id 集合为空或全为 null 时不许查询数据库 —— {@code IN ()} 是 SQL 语法错误，
 * 运营没勾选任何行就收到 500 是最难看的失败方式；
 * ② id 数量超过上限（200）时明确拒绝，而不是静默截断 —— 超大的 {@code IN} 列表会把这条本来很轻的
 * 查询拖成慢查询，而截断会让运营误以为"看到的就是全部"；
 * ③ 去重并保持顺序稳定后再发起一次批量查询 —— 前端按 brandId 回填结果，重复 id 会被算两遍。
 */
class BrandCountGuardTest {

    private final PmsBrandCountDao countDao = mock(PmsBrandCountDao.class);
    private final PmsBrandServiceImpl service = new PmsBrandServiceImpl();

    BrandCountGuardTest() {
        ReflectionTestUtils.setField(service, "brandCountDao", countDao);
    }

    @Test
    @DisplayName("批172 判据①：ids 为空 ⇒ 返回空表且⛔ 一条 SQL 都不发（IN () 会让数据库报语法错）")
    void emptyIdsNeverReachesTheDatabase() {
        assertThat(service.countProductsAndComments(new ArrayList<>())).isEmpty();

        verify(countDao, never()).countByBrandIds(anyList());
    }

    @Test
    @DisplayName("批172 判据②：ids 里全是 null 也归到「空」这一档（脏输入不许变成一条 IN (NULL) 查询）")
    void allNullIdsAreTreatedAsEmpty() {
        assertThat(service.countProductsAndComments(Arrays.asList(null, null))).isEmpty();

        verify(countDao, never()).countByBrandIds(anyList());
    }

    @Test
    @DisplayName("批172 判据③：超上限明确拒绝，⛔ 不是静默截断（截断会让运营以为「这个数字就是全部」）")
    void tooManyIdsAreRejectedNotTruncated() {
        List<Long> ids = new ArrayList<>();
        for (long i = 1; i <= 201; i++) {
            ids.add(i);
        }

        assertThatThrownBy(() -> service.countProductsAndComments(ids))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("200");
        verify(countDao, never()).countByBrandIds(anyList());
    }

    @Test
    @DisplayName("批172 判据④：去重后一次批量查（阳性对照：{7,7,9} 只该问两个品牌，且 DAO 的返回值原样带出）")
    void duplicatesAreCollapsedAndResultPassesThrough() {
        PmsBrandCount seven = new PmsBrandCount();
        seven.setBrandId(7L);
        seven.setProductCount(3L);
        seven.setCommentCount(5L);
        when(countDao.countByBrandIds(anyList())).thenReturn(List.of(seven));

        List<PmsBrandCount> got = service.countProductsAndComments(Arrays.asList(7L, 7L, 9L, null));

        org.mockito.ArgumentCaptor<List<Long>> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(countDao).countByBrandIds(captor.capture());
        assertThat(captor.getValue()).containsExactly(7L, 9L);
        assertThat(got).hasSize(1);
        assertThat(got.get(0).getProductCount()).isEqualTo(3L);
    }
}
