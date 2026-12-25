package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsSkuStockServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.product.dao.PmsSkuStockDao;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 后台修改库存（{@link PmsSkuStockServiceImpl#update}）的并发守卫测试：先查后写之间的竞态窗口。
 *
 * <p>该路径分两步：先 {@code SELECT} 读出 lock_stock 做前置校验，再由
 * {@code PmsSkuStockDao#updateList} 执行 {@code ON DUPLICATE KEY UPDATE stock = VALUES(stock)}。
 * 两步之间若有下单把货锁走，写进去的就会是 {@code stock < lock_stock} 的负可售账面 ——
 * 正是 {@code anomalies()} 对账 SQL 要报出的缺陷形状（种子库 sku 98/102 的脏数据即由此产生）。
 *
 * <p>SQL 侧守卫（{@code IF(VALUES(stock) >= IFNULL(lock_stock,0), ...)}）需要真 MySQL 才能执行，
 * 纯单元测试覆盖不到；本类只验证 Java 侧的这一半：写后回读比对，发现被并发锁定时整笔作废、
 * 报错文案说清是哪一行被锁，并确认写操作确实发生过。SQL 侧行为由 {@code SkuStockLockGuardIT}
 * 在真 MySQL 上覆盖。
 */
class PmsSkuStockConcurrentLockTest {

    private static final long PID = 7L;
    private static final long SKU_ID = 500L;

    private PmsSkuStockMapper skuStockMapper;
    private PmsSkuStockDao skuStockDao;
    private PmsSkuStockServiceImpl service;

    @BeforeEach
    void setUp() {
        skuStockMapper = mock(PmsSkuStockMapper.class);
        skuStockDao = mock(PmsSkuStockDao.class);
        PmsProductMapper productMapper = mock(PmsProductMapper.class);
        service = new PmsSkuStockServiceImpl();
        ReflectionTestUtils.setField(service, "skuStockMapper", skuStockMapper);
        ReflectionTestUtils.setField(service, "skuStockDao", skuStockDao);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        PmsProduct product = new PmsProduct();
        product.setId(PID);
        product.setDeleteStatus(0);
        when(productMapper.selectByPrimaryKey(PID)).thenReturn(product);
    }

    private static PmsSkuStock sku(Integer stock, Integer lockStock) {
        PmsSkuStock row = new PmsSkuStock();
        row.setId(SKU_ID);
        row.setProductId(PID);
        row.setSkuCode("SKU-500");
        row.setPrice(new BigDecimal("99.00"));
        row.setStock(stock);
        row.setLockStock(lockStock);
        return row;
    }

    /** 调用方提交的那一行（后台表单里的新库存），与库里读回来的行是两个对象 */
    private static PmsSkuStock submitted(int stock) {
        PmsSkuStock row = new PmsSkuStock();
        row.setId(SKU_ID);
        row.setSkuCode("SKU-500");
        row.setPrice(new BigDecimal("99.00"));
        row.setStock(stock);
        return row;
    }

    @Test
    @DisplayName("判据③a：SELECT 时没人在锁货、写完后已被锁 3 件 ⇒ 本次改量作废并报错（不是静默半套）")
    void concurrentLockMakesTheWriteRefuseAndTheRequestFail() {
        // 第一次读（写前校验）：lock_stock=0，提交 3 合法；第二次读（写后回读）：库存仍是 5、已被锁 3
        when(skuStockMapper.selectByPrimaryKey(anyLong()))
                .thenReturn(sku(5, 0))
                .thenReturn(sku(5, 3));
        when(skuStockDao.updateList(any())).thenReturn(1);

        ApiException e = assertThrows(ApiException.class,
                () -> service.update(PID, Collections.singletonList(submitted(3))));
        assertTrue(e.getMessage().contains("刚被在途订单锁定"), "实得：" + e.getMessage());
        assertTrue(e.getMessage().contains("SKU-500"), "报错要点名是哪一行，实得：" + e.getMessage());
        // 同时确认请求确实执行到了写库存那一步，而不是在前置校验就被拒 —— 否则写后回读守卫根本没被触发
        verify(skuStockDao).updateList(any());
    }

    @Test
    @DisplayName("判据③b：回读与提交值一致 ⇒ 正常返回写入行数（守卫不许把普通改库存挡死）")
    void normalEditStillPasses() {
        when(skuStockMapper.selectByPrimaryKey(anyLong()))
                .thenReturn(sku(5, 0))
                .thenReturn(sku(3, 3));
        when(skuStockDao.updateList(any())).thenReturn(1);

        assertEquals(1, service.update(PID, Collections.singletonList(submitted(3))));
    }

    @Test
    @DisplayName("判据③c：lock_stock 为 NULL（没人锁货）时回读照样相等 ⇒ 不报（IFNULL 三值逻辑那一坑）")
    void nullLockStockIsTreatedAsZero() {
        when(skuStockMapper.selectByPrimaryKey(anyLong()))
                .thenReturn(sku(5, null))
                .thenReturn(sku(4, null));
        when(skuStockDao.updateList(any())).thenReturn(1);

        assertEquals(1, service.update(PID, Collections.singletonList(submitted(4))));
    }

    @Test
    @DisplayName("判据③d：回读拿不到行（被并发删掉）同样作废本次请求")
    void vanishedRowAlsoFailsLoud() {
        when(skuStockMapper.selectByPrimaryKey(anyLong()))
                .thenReturn(sku(5, 0))
                .thenReturn(null);
        when(skuStockDao.updateList(any())).thenReturn(1);

        assertThrows(ApiException.class, () -> service.update(PID, Collections.singletonList(submitted(3))));
    }
}
