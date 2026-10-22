package com.dev.mall.it;

import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductCategory;
import com.dev.mall.model.PmsProductCategoryExample;
import com.dev.mall.mapper.PmsProductCategoryMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.service.PmsProductService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 「整类转移」在真实 MySQL（独立容器）上的行为验证：把一个分类的商品整体转移到另一个分类时，
 * 只搬源分类下的商品、别的分类一件不动，且 {@code product_category_id} 与 {@code product_category_name}
 * 两列同步更新；与按商品 id 列表转移的用例互为补充，各自覆盖一种入口。
 *
 * <p>为什么单测不够：{@code ProductCategoryTransferTest} 基于 mock，断的是
 * {@code selectByExample}/{@code updateByExampleSelective} 的调用形状；真库上真正起作用的是
 * 那条 UPDATE 的 WHERE 条件（{@code product_category_id = 源分类}）——WHERE 写宽了（比如漏掉整个条件）
 * 会把别的分类的商品一起搬走，mock 测试发现不了这种错误。
 *
 * <p>夹具：复制两条种子商品插入源分类、复制一条插入第三个分类；id 由数据库自增生成（MBG 生成的
 * insert 列清单不含 id），插入后读回 {@code getId()} 记账。{@code @AfterEach} 逐条删除并断言已删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b191-wholecat-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class ProductCategoryTransferWholeIT {

    private static final long SEED_PRODUCT = 26L;
    private final List<Long> mine = new ArrayList<>();

    @Autowired
    private PmsProductService productService;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsProductCategoryMapper productCategoryMapper;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @AfterEach
    void removeFixtures() {
        for (long id : mine) {
            productMapper.deleteByPrimaryKey(id);
            assertThat(productMapper.selectByPrimaryKey(id)).as("本类不得留下残留商品 id=" + id).isNull();
        }
        mine.clear();
    }

    private List<PmsProductCategory> categories() {
        List<PmsProductCategory> all = productCategoryMapper.selectByExample(new PmsProductCategoryExample());
        assertThat(all).as("夹具需要至少三条种子分类").hasSizeGreaterThanOrEqualTo(3);
        return all;
    }

    private long insertProduct(Long categoryId, String categoryName) {
        PmsProduct seed = productMapper.selectByPrimaryKey(SEED_PRODUCT);
        assertThat(seed).as("夹具基准商品 26 必须在").isNotNull();
        PmsProduct p = new PmsProduct();
        BeanUtils.copyProperties(seed, p);
        p.setId(null);
        p.setName("IT-批191-" + UUID.randomUUID());
        p.setProductSn("IT191-" + UUID.randomUUID());
        p.setProductCategoryId(categoryId);
        p.setProductCategoryName(categoryName);
        assertThat(productMapper.insert(p)).isEqualTo(1);
        Long id = p.getId();
        assertThat(id).isNotNull();
        mine.add(id);
        return id;
    }

    private PmsProduct reload(long id) {
        PmsProduct row = productMapper.selectByPrimaryKey(id);
        assertThat(row).as("商品 " + id + " 应在").isNotNull();
        return row;
    }

    @Test
    @DisplayName("批191 判据①：整类转移 ⇒ 只搬源类的商品，别的分类一件不动；两列同改")
    void movesOnlyTheSourceCategoryProducts() {
        List<PmsProductCategory> cats = categories();
        Long source = cats.get(0).getId();
        String sourceName = cats.get(0).getName();
        Long target = cats.get(1).getId();
        String targetName = cats.get(1).getName();
        Long other = cats.get(2).getId();

        long a = insertProduct(source, sourceName);
        long b = insertProduct(source, sourceName);
        long elsewhere = insertProduct(other, cats.get(2).getName());

        int moved = productService.transferProductCategory(source, target);

        assertThat(moved).isEqualTo(2);
        assertThat(reload(a).getProductCategoryId()).isEqualTo(target);
        assertThat(reload(a).getProductCategoryName()).as("分类名跟着改（两列同改）").isEqualTo(targetName);
        assertThat(reload(b).getProductCategoryId()).isEqualTo(target);
        assertThat(reload(elsewhere).getProductCategoryId()).as("🔴 别的分类的商品不许被搬走").isEqualTo(other);
    }

    @Test
    @DisplayName("批191 判据②：源类已空（或回放）⇒ 0 行且不算错")
    void emptySourceIsZeroNotAnError() {
        List<PmsProductCategory> cats = categories();
        Long source = cats.get(0).getId();
        Long target = cats.get(1).getId();
        long a = insertProduct(source, cats.get(0).getName());

        assertThat(productService.transferProductCategory(source, target)).isEqualTo(1);
        assertThat(productService.transferProductCategory(source, target)).as("回放 0 行").isZero();
        assertThat(reload(a).getProductCategoryId()).isEqualTo(target);
    }

    @Test
    @DisplayName("批191 判据③：源=目标 / 目标不存在 ⇒ 零写入")
    void guardsRejectWithZeroWrites() {
        List<PmsProductCategory> cats = categories();
        Long source = cats.get(0).getId();
        long a = insertProduct(source, cats.get(0).getName());
        Long before = reload(a).getProductCategoryId();

        assertThatThrownBy(() -> productService.transferProductCategory(source, source))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不能与源分类相同");
        assertThatThrownBy(() -> productService.transferProductCategory(source, 4_242_424L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("目标分类不存在");

        assertThat(reload(a).getProductCategoryId()).as("两次拒绝都不得改库").isEqualTo(before);
    }
}
