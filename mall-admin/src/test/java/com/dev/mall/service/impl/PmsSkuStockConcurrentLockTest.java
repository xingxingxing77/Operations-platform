package com.dev.mall.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.dao.PmsSkuStockDao;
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
 * 批336 判据③ · 后台改库存的「先查后写」窗口（{@link PmsSkuStockServiceImpl#update}）。
 *
 * <p>改前的守卫只长在 Java 里：{@code SELECT} 出 lock_stock 判一次，随后交给
 * {@code PmsSkuStockDao#updateList} 那句 {@code ON DUPLICATE KEY UPDATE stock = VALUES(stock)} ——
 * 两句之间下单把货锁上，写进去的就是 {@code stock < lock_stock} 的负可售账面，
 * 正是同文件下面 {@code anomalies()} 那条对账 SQL 要报的缺陷形状（也是种子库 sku 98/102 的来源）。
 *
 * <p>🔴 这一类判据**证不了 SQL 那一半**：{@code IF(VALUES(stock) >= IFNULL(lock_stock,0), ...)} 要真 MySQL 才算得出来，
 * 单测档没有容器。所以本类钉的是「没生效必须说清楚并整笔回滚」这一支（回读比对 + 报错文案 + 写确实发生过），
 * SQL 那一支留给本批的 IT（见 logs 的三分法：那半是 🟡 未实测，恢复后第一条命令写在日志里）。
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
        // 第一读（前置校验）：lock_stock=0 ⇒ 提交 3 合法；第二读（写后回读）：库存仍是 5、已被锁 3
        when(skuStockMapper.selectByPrimaryKey(anyLong()))
                .thenReturn(sku(5, 0))
                .thenReturn(sku(5, 3));
        when(skuStockDao.updateList(any())).thenReturn(1);

        ApiException e = assertThrows(ApiException.class,
                () -> service.update(PID, Collections.singletonList(submitted(3))));
        assertTrue(e.getMessage().contains("刚被在途订单锁定"), "实得：" + e.getMessage());
        assertTrue(e.getMessage().contains("SKU-500"), "报错要点名是哪一行，实得：" + e.getMessage());
        // 阳性对照：请求确实走到过写那一步（⛔ 不许是"前置校验就拒了"的假绿）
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
