package com.dev.mall.portal.product.dao;

import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.marketing.dto.PromotionProduct;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.junit4.SpringRunner;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 前台商品查询逻辑集成测试（需真实 MySQL 与 mall.sql 演示数据）
 */
@Tag("integration")
@SpringBootTest(properties = "mall.internal.token=it-trans-placeholder-not-a-secret")
public class PortalProductDaoTests {
    @Autowired
    private PortalProductDao portalProductDao;
    @Test
    public void testGetPromotionProductList(){
        List<Long> ids = new ArrayList<>();
        ids.add(26L);
        ids.add(27L);
        ids.add(28L);
        ids.add(29L);
        List<PromotionProduct> promotionProductList = portalProductDao.getPromotionProductList(ids);
        assertEquals(4,promotionProductList.size());
    }
}
