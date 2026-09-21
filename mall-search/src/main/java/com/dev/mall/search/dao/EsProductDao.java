package com.dev.mall.search.dao;

import com.dev.mall.search.domain.EsProduct;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 搜索商品管理自定义Dao
 */
public interface EsProductDao {
    /**
     * 获取指定ID的搜索商品
     */
    List<EsProduct> getAllEsProductList(@Param("id") Long id);

    /**
     * 按主键升序取一批商品 id（不含属性 join），用于把全量导入切成有界批次
     */
    List<Long> getPublishProductIdsAfter(@Param("afterId") Long afterId, @Param("limit") int limit);

    /**
     * 按商品 id 集合取完整搜索文档。必须整批按 id 取，不能对 join 结果直接 LIMIT：
     * LIMIT 切的是「商品×属性」的行数，会把同一个商品的属性列表劈成两半，后写的那半把前半覆盖掉
     */
    List<EsProduct> getEsProductListByIds(@Param("ids") List<Long> ids);
}
