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
 * {@code transferProductCategoryByIds}（按 ids 批量转移商品分类）在真实 MySQL 上的行为
 * （独立容器数据库）。
 *
 * <p>为什么单测不够：单测 {@code ProductCategoryTransferByIdsTest} 把 {@code PmsProductMapper}
 * 打了桩，断言的是 Example 对象长什么样；而这条链最危险的是那句 SQL 本身——
 * {@code UPDATE pms_product SET ... WHERE (id IN (...) AND product_category_id <> ?)
 * OR (id IN (...) AND product_category_id IS NULL)}。三值逻辑下若 {@code OR ... IS NULL} 分支
 * 没进 WHERE，分类为 NULL 的商品不会被移动，而单测从来看不到这件事（它连真 SQL 都没发）。
 *
 * <p>夹具的商品 id 由库自增决定：MBG 生成的 {@code insert} 列清单不含 id（插入后靠
 * {@code SELECT LAST_INSERT_ID()} 回填），调用方传进去的 id 会被丢掉——所以本类插完读回
 * {@code p.getId()} 再用。商品名/货号带 UUID，避免与其它集成测试的夹具撞。
 * {@code @AfterEach} 逐条删净并回读确认为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b189-cattransfer-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class ProductCategoryTransferByIdsIT {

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
        assertThat(all).as("夹具需要至少两条种子分类").hasSizeGreaterThanOrEqualTo(2);
        return all;
    }

    /** 复制一件种子商品成一个新夹具行；id 交给库自增，返回**回填后的真 id**。 */
    private long insertProduct(Long categoryId) {
        PmsProduct seed = productMapper.selectByPrimaryKey(SEED_PRODUCT);
        assertThat(seed).as("夹具基准商品 26 必须在").isNotNull();
        PmsProduct p = new PmsProduct();
        BeanUtils.copyProperties(seed, p);
        p.setId(null); // MBG 的 insert 列清单不含 id，这里显式置空以免误导
        p.setName("IT-批189-" + UUID.randomUUID());
        p.setProductSn("IT189-" + UUID.randomUUID());
        p.setProductCategoryId(categoryId);
        p.setProductCategoryName(categoryId == null ? null : "IT-原分类");
        assertThat(productMapper.insert(p)).isEqualTo(1);
        Long id = p.getId();
        assertThat(id).as("自增 id 应被 LAST_INSERT_ID() 回填").isNotNull();
        mine.add(id);
        return id;
    }

    private Long categoryOf(long id) {
        PmsProduct row = productMapper.selectByPrimaryKey(id);
        assertThat(row).as("商品 " + id + " 应在").isNotNull();
        return row.getProductCategoryId();
    }

    private String categoryNameOf(long id) {
        return productMapper.selectByPrimaryKey(id).getProductCategoryName();
    }

    @Test
    @DisplayName("批189 判据①：分类为 NULL 的商品也在 ids 里 ⇒ 真的被指派（批180 那条 OR IS NULL 的承重格）")
    void nullCategoryProductsAreAssignedToo() {
        List<PmsProductCategory> cats = categories();
        Long target = cats.get(0).getId();
        String targetName = cats.get(0).getName();
        Long other = cats.get(1).getId();
        assertThat(other).as("夹具需要两条不同的分类").isNotEqualTo(target);

        long idDiff = insertProduct(other);      // 分类非空但与目标不同
        long idNull = insertProduct(null);       // 分类为 NULL ← OR ... IS NULL 分支要覆盖的核心场景
        long idAlready = insertProduct(target);  // 已在目标分类（不该被计入）
        long idOutside = insertProduct(null);    // NULL 但不在 ids 里（对照组：不许被顺带移动）

        int moved = productService.transferProductCategoryByIds(List.of(idDiff, idNull, idAlready), target);

        assertThat(moved).as("只移动「不同分类」与「NULL 分类」两条").isEqualTo(2);
        assertThat(categoryOf(idDiff)).isEqualTo(target);
        assertThat(categoryNameOf(idDiff)).as("分类名要跟着改（两列同改）").isEqualTo(targetName);
        assertThat(categoryOf(idNull)).as("🔴 NULL 分类的商品必须被指派").isEqualTo(target);
        assertThat(categoryNameOf(idNull)).isEqualTo(targetName);
        assertThat(categoryOf(idAlready)).as("已在目标分类 ⇒ 不动它").isEqualTo(target);
        assertThat(categoryOf(idOutside)).as("不在 ids 的 NULL 商品不许被带上").isNull();
    }

    @Test
    @DisplayName("批189 判据②：回放（全部已在目标）⇒ 0 行且不算错")
    void replayIsIdempotentZeroRows() {
        List<PmsProductCategory> cats = categories();
        Long target = cats.get(0).getId();
        long id = insertProduct(cats.get(1).getId());

        assertThat(productService.transferProductCategoryByIds(List.of(id), target)).isEqualTo(1);
        assertThat(productService.transferProductCategoryByIds(List.of(id), target)).as("回放 0 行").isZero();
        assertThat(categoryOf(id)).isEqualTo(target);
    }

    @Test
    @DisplayName("批189 判据③：空 ids / 目标不存在 ⇒ 零写入（守卫先于写路径）")
    void guardsRejectWithZeroWrites() {
        List<PmsProductCategory> cats = categories();
        Long target = cats.get(0).getId();
        long id = insertProduct(cats.get(1).getId());
        Long before = categoryOf(id);

        assertThatThrownBy(() -> productService.transferProductCategoryByIds(List.of(), target))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("先勾选");
        assertThatThrownBy(() -> productService.transferProductCategoryByIds(List.of(id), 4_242_424L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("目标分类不存在");

        assertThat(categoryOf(id)).as("两次拒绝都不得改库").isEqualTo(before);
    }
}
