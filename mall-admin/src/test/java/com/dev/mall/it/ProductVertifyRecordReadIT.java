package com.dev.mall.it;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsProductVertifyRecordMapper;
import com.dev.mall.model.PmsProductVertifyRecord;
import com.dev.mall.model.PmsProductVertifyRecordExample;
import com.dev.mall.service.PmsProductService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 商品核验记录只读接口的真库集成测试（独立 MySQL 容器）。
 *
 * <p>为什么 mock 单测不够：配套的 {@code ProductVertifyRecordReadTest} 把两枚 mapper 全部打桩，
 * 只能断言「查询条件带等值与排序」的构造；真库上还要量三件事：① 那条 SELECT 的列名与排序在真实表上
 * 能执行（写错一个列名桩测不会失败）；② 「先确认商品存在再查子表」守卫的可观测行为——商品不存在时
 * 返回空表、不抛异常；③ 排序确实按 {@code create_time desc}。
 *
 * <p>夹具：排序用例插入本类自己的两行记录（商品复用种子数据 26，记录由 {@code @AfterEach} 清理）；
 * 其余用例只读种子数据（商品 1 有种子核验记录、商品 26 没有）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b195-vertify-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class ProductVertifyRecordReadIT {

    private static final long SEED_WITH_RECORD = 1L;
    private static final long SEED_WITHOUT_RECORD = 26L;
    private final List<Long> mine = new ArrayList<>();

    @Autowired
    private PmsProductService productService;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsProductVertifyRecordMapper vertifyRecordMapper;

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
            vertifyRecordMapper.deleteByPrimaryKey(id);
            assertThat(vertifyRecordMapper.selectByPrimaryKey(id)).as("本类不得留下残留核验记录 id=" + id).isNull();
        }
        mine.clear();
    }

    private long insertRecord(Long productId, Date when, String detail) {
        PmsProductVertifyRecord r = new PmsProductVertifyRecord();
        r.setProductId(productId);
        r.setCreateTime(when);
        r.setVertifyMan("IT批195");
        r.setStatus(1);
        r.setDetail(detail);
        assertThat(vertifyRecordMapper.insert(r)).isEqualTo(1);
        Long id = r.getId();
        assertThat(id).as("自增 id 应被回填").isNotNull();
        mine.add(id);
        return id;
    }

    @Test
    @DisplayName("批195 判据①：有记录的商品 ⇒ 返回它的记录，且每行 productId 都是它（真表的列名对得上）")
    void returnsRecordsAndTheyBelongToThatProduct() {
        List<PmsProductVertifyRecord> rows = productService.listVertifyRecords(SEED_WITH_RECORD);
        assertThat(rows).as("种子商品 1 有核验记录").isNotEmpty();
        assertThat(rows).allSatisfy(r -> assertThat(r.getProductId()).isEqualTo(SEED_WITH_RECORD));
        assertThat(rows.get(0).getVertifyMan()).isNotNull();
    }

    @Test
    @DisplayName("批195 判据②：没记录的商品 / 商品不存在 ⇒ 一律空表且不抛（先判商品在再查子表这条守卫）")
    void emptyForNoRecordsAndForUnknownProduct() {
        assertThat(productMapper.selectByPrimaryKey(SEED_WITHOUT_RECORD)).as("夹具前提：商品 26 在").isNotNull();
        assertThat(productService.listVertifyRecords(SEED_WITHOUT_RECORD)).as("有商品没记录 ⇒ 空表").isEmpty();
        assertThat(productService.listVertifyRecords(4_242_424L)).as("商品不存在 ⇒ 空表且不抛").isEmpty();
        assertThat(productService.listVertifyRecords(null)).as("null 也走同一条守卫").isEmpty();
    }

    @Test
    @DisplayName("批195 判据③：多行按 create_time desc（新在前）")
    void newestFirst() {
        long older = insertRecord(SEED_WITHOUT_RECORD, new Date(1_600_000_000_000L), "IT批195-old");
        long newer = insertRecord(SEED_WITHOUT_RECORD, new Date(1_700_000_000_000L), "IT批195-new");

        List<PmsProductVertifyRecord> rows = productService.listVertifyRecords(SEED_WITHOUT_RECORD);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getId()).as("新的排前面").isEqualTo(newer);
        assertThat(rows.get(1).getId()).isEqualTo(older);
    }
}
