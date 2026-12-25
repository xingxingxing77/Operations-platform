package com.dev.mall.admin.product.service;

import com.dev.mall.admin.product.dto.PmsBrandParam;
import com.dev.mall.model.PmsBrand;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 商品品牌Service
 */
public interface PmsBrandService {
    /**
     * 获取所有品牌
     */
    List<PmsBrand> listAllBrand();

    /**
     * 创建品牌
     */
    int createBrand(PmsBrandParam pmsBrandParam);

    /**
     * 修改品牌
     */
    @Transactional
    int updateBrand(Long id, PmsBrandParam pmsBrandParam);

    /**
     * 删除品牌
     */
    int deleteBrand(Long id);

    /**
     * 批量删除品牌
     */
    int deleteBrand(List<Long> ids);

    /**
     * 分页查询品牌
     */
    List<PmsBrand> listBrand(String keyword, int pageNum, int pageSize);

    /**
     * 获取品牌
     */
    PmsBrand getBrand(Long id);

    /**
     * 修改显示状态
     */
    int updateShowStatus(List<Long> ids, Integer showStatus);

    /**
     * 修改厂家制造商状态
     */
    int updateFactoryStatus(List<Long> ids, Integer factoryStatus);

    /**
     * 按品牌 id 批量取「商品数 / 评价数」（后台品牌列表的两个数字，含义见 {@code PmsBrandCount} 类注释）。
     *
     * @param brandIds 当页品牌的 id；null 元素与重复 id 由实现去掉
     * @return 每个存在的品牌一行；不存在的 id 不补零行（0 与「没这个品牌」是两件事）
     * @throws IllegalArgumentException 去重后仍超过 200 个 id（静默截断会让运营误以为这个数字就是全部）
     */
    List<com.dev.mall.admin.product.dto.PmsBrandCount> countProductsAndComments(List<Long> brandIds);
}
