package com.dev.mall.it;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.dto.PmsProductParam;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsProductOperateLogMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductOperateLog;
import com.dev.mall.model.PmsProductOperateLogExample;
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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 商品更新写 {@code pms_product_operate_log} 操作日志的行为（真实 MySQL 数据库上的写路径）。
 *
 * <p>已有的 {@code ProductOperateLogTest} 是纯 mock 单测，只能断言 {@code buildOperateLog}
 * 返回值的形状；真实数据库上要验证的是两件 mock 测不到的事：
 * 一是价格相关字段的新旧值比对确实把一行日志写进了 {@code pms_product_operate_log}；
 * 二是 MyBatis selective 更新语义在真库上成立——param 没提交的字段不会进入 UPDATE 语句，
 * 因而不能被日志当成「该字段变成了 null」的假变化。
 *
 * <p>夹具：复制一条种子商品（id 交给数据库自增，插入后读回 {@code getId()}）；
 * 操作日志表没有种子数据，行数从 0 起算。{@code @AfterEach} 先删日志行、再删商品，并回读确认为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b193-oplog-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class ProductOperateLogWriteIT {

    private static final long SEED_PRODUCT = 26L;
    private final List<Long> mine = new ArrayList<>();

    @Autowired
    private PmsProductService productService;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsProductOperateLogMapper logMapper;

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
            PmsProductOperateLogExample lx = new PmsProductOperateLogExample();
            lx.createCriteria().andProductIdEqualTo(id);
            logMapper.deleteByExample(lx);
            productMapper.deleteByPrimaryKey(id);
            assertThat(productMapper.selectByPrimaryKey(id)).as("本类不得留下残留商品 id=" + id).isNull();
            assertThat(logRows(id)).as("日志行也要删净").isZero();
        }
        mine.clear();
    }

    private long insertProduct() {
        PmsProduct seed = productMapper.selectByPrimaryKey(SEED_PRODUCT);
        assertThat(seed).as("夹具基准商品 26 必须在").isNotNull();
        PmsProduct p = new PmsProduct();
        BeanUtils.copyProperties(seed, p);
        p.setId(null);
        p.setName("IT-批193-" + UUID.randomUUID());
        p.setProductSn("IT193-" + UUID.randomUUID());
        assertThat(productMapper.insert(p)).isEqualTo(1);
        Long id = p.getId();
        assertThat(id).isNotNull();
        mine.add(id);
        return id;
    }

    private long logRows(long productId) {
        PmsProductOperateLogExample ex = new PmsProductOperateLogExample();
        ex.createCriteria().andProductIdEqualTo(productId);
        return logMapper.countByExample(ex);
    }

    private PmsProductParam paramOf(long id) {
        PmsProductParam p = new PmsProductParam();
        p.setId(id);
        return p;
    }

    @Test
    @DisplayName("批193 判据①：真改一次市场价 ⇒ 恰一行日志，old/new 与操作人齐（selective 语义下别的维度为空）")
    void realPriceChangeWritesExactlyOneRow() {
        long id = insertProduct();
        BigDecimal oldPrice = productMapper.selectByPrimaryKey(id).getOriginalPrice();
        BigDecimal newPrice = oldPrice.add(new BigDecimal("12.34"));
        assertThat(logRows(id)).as("本表种子零行 ⇒ 起点为 0").isZero();

        PmsProductParam p = paramOf(id);
        p.setOriginalPrice(newPrice);
        productService.update(id, p);

        assertThat(logRows(id)).as("四维真变化 ⇒ 一行").isEqualTo(1);
        PmsProductOperateLogExample ex = new PmsProductOperateLogExample();
        ex.createCriteria().andProductIdEqualTo(id);
        PmsProductOperateLog row = logMapper.selectByExample(ex).get(0);
        assertThat(row.getPriceOld()).isEqualByComparingTo(oldPrice);
        assertThat(row.getPriceNew()).isEqualByComparingTo(newPrice);
        assertThat(row.getSalePriceNew()).as("没提交销售价 ⇒ 不许当成「变成 null」的假变化").isNull();
        assertThat(row.getOperateMan()).as("无会话上下文 ⇒ system 兜底").isNotNull();
        assertThat(row.getCreateTime()).isNotNull();
        assertThat(productMapper.selectByPrimaryKey(id).getOriginalPrice()).isEqualByComparingTo(newPrice);
    }

    @Test
    @DisplayName("批193 判据②：只提交非价检字段 ⇒ update 真跑了，但价检四维全没提交 ⇒ 一行日志都不记")
    void unsubmittedPriceDimensionsDoNotCountAsChange() {
        long id = insertProduct();
        PmsProduct before = productMapper.selectByPrimaryKey(id);
        String newName = "IT-批193-" + UUID.randomUUID();

        PmsProductParam p = paramOf(id);
        p.setName(newName); // 只提交名字（非价格字段，不应被记为变更）
        productService.update(id, p);

        assertThat(logRows(id)).as("价检四维全没提交 ⇒ 不算变化").isZero();
        assertThat(productMapper.selectByPrimaryKey(id).getName()).as("阳性对照：名字确实改了，说明 update 真跑过").isEqualTo(newName);
        assertThat(productMapper.selectByPrimaryKey(id).getOriginalPrice()).isEqualByComparingTo(before.getOriginalPrice());
    }

    @Test
    @DisplayName("批193 判据③：同值重放 ⇒ 不再记行（compareTo 判等，回放不算变化）")
    void replayWithSameValueWritesNoSecondRow() {
        long id = insertProduct();
        BigDecimal newPrice = productMapper.selectByPrimaryKey(id).getOriginalPrice().add(new BigDecimal("5.00"));

        PmsProductParam p = paramOf(id);
        p.setOriginalPrice(newPrice);
        productService.update(id, p);
        assertThat(logRows(id)).isEqualTo(1);

        productService.update(id, p); // 同一值再来一次
        assertThat(logRows(id)).as("同值不算变化 ⇒ 仍只有一行").isEqualTo(1);
    }

    @Test
    @DisplayName("批194 判据④：空 body ⇒ 清话术的业务错误（不再是 MBG 那条没有 SET 的 SQL 报出来的错）")
    void emptyBodyIsRejectedWithASentenceNotABrokenSql() {
        long id = insertProduct();
        assertThat(logRows(id)).isZero();

        assertThatThrownBy(() -> productService.update(id, paramOf(id)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("没有任何商品字段要更新");

        assertThat(logRows(id)).as("一行日志都不许记").isZero();
        assertThat(productMapper.selectByPrimaryKey(id)).as("商品行也不许被动").isNotNull();
    }
}
