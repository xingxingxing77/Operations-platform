package com.dev.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.dto.PmsBrandParam;
import com.dev.mall.mapper.PmsBrandMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsBrand;
import com.dev.mall.model.PmsBrandExample;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductExample;
import com.dev.mall.service.PmsBrandService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 商品品牌Service实现类
 */
@Service
public class PmsBrandServiceImpl implements PmsBrandService {

    /** 批172 · 一次批量计数的 id 上限（分页 5~20 行的两倍余量；超了必须报错，⛔ 不静默截断）。 */
    static final int MAX_COUNT_IDS = 200;
    @Autowired
    private PmsBrandMapper brandMapper;
    @Autowired
    private PmsProductMapper productMapper;
    /** 批172 · 品牌计数的只读 DAO（口径与为什么手写见 {@code PmsBrandCountDao} 的类注释）。 */
    @Autowired
    private com.dev.mall.dao.PmsBrandCountDao brandCountDao;

    @Override
    public List<PmsBrand> listAllBrand() {
        return brandMapper.selectByExample(new PmsBrandExample());
    }

    @Override
    public int createBrand(PmsBrandParam pmsBrandParam) {
        PmsBrand pmsBrand = new PmsBrand();
        BeanUtils.copyProperties(pmsBrandParam, pmsBrand);
        //如果创建时首字母为空，取名称的第一个为首字母
        if (StringUtils.isEmpty(pmsBrand.getFirstLetter())) {
            pmsBrand.setFirstLetter(pmsBrand.getName().substring(0, 1));
        }
        return brandMapper.insertSelective(pmsBrand);
    }

    @Override
    public int updateBrand(Long id, PmsBrandParam pmsBrandParam) {
        PmsBrand pmsBrand = new PmsBrand();
        BeanUtils.copyProperties(pmsBrandParam, pmsBrand);
        pmsBrand.setId(id);
        //如果创建时首字母为空，取名称的第一个为首字母
        if (StringUtils.isEmpty(pmsBrand.getFirstLetter())) {
            pmsBrand.setFirstLetter(pmsBrand.getName().substring(0, 1));
        }
        //更新品牌时要更新商品中的品牌名称
        PmsProduct product = new PmsProduct();
        product.setBrandName(pmsBrand.getName());
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andBrandIdEqualTo(id);
        productMapper.updateByExampleSelective(product,example);
        return brandMapper.updateByPrimaryKeySelective(pmsBrand);
    }

    @Override
    public int deleteBrand(Long id) {
        return brandMapper.deleteByPrimaryKey(id);
    }

    @Override
    public int deleteBrand(List<Long> ids) {
        PmsBrandExample pmsBrandExample = new PmsBrandExample();
        pmsBrandExample.createCriteria().andIdIn(ids);
        return brandMapper.deleteByExample(pmsBrandExample);
    }

    @Override
    public List<PmsBrand> listBrand(String keyword, int pageNum, int pageSize) {
        PageHelper.startPage(pageNum, pageSize);
        PmsBrandExample pmsBrandExample = new PmsBrandExample();
        pmsBrandExample.setOrderByClause("sort desc");
        PmsBrandExample.Criteria criteria = pmsBrandExample.createCriteria();
        if (!StringUtils.isEmpty(keyword)) {
            criteria.andNameLike("%" + keyword + "%");
        }
        return brandMapper.selectByExample(pmsBrandExample);
    }

    @Override
    public PmsBrand getBrand(Long id) {
        return brandMapper.selectByPrimaryKey(id);
    }

    /**
     * 批172 · 入参守卫 + 一次批量查（⛔ 不是逐行 count）。
     *
     * <p>🔴 为什么先归一化再问库：{@code IN ()} 是语法错（空集合打到 DAO 就是 SQL 异常 ⇒ 运营点一下没选中的行收到 500），
     * 而 2 万个 id 的 {@code IN} 列表会把这条本来很轻的查询变成一条慢查询。两种都在**发出去之前**挡掉。
     */
    @Override
    public java.util.List<com.dev.mall.dto.PmsBrandCount> countProductsAndComments(java.util.List<Long> brandIds) {
        if (brandIds == null || brandIds.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.LinkedHashSet<Long> distinct = new java.util.LinkedHashSet<>();
        for (Long id : brandIds) {
            if (id != null) {
                distinct.add(id);
            }
        }
        if (distinct.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        if (distinct.size() > MAX_COUNT_IDS) {
            throw new IllegalArgumentException("单次最多查询 " + MAX_COUNT_IDS + " 个品牌的计数，本次 " + distinct.size() + " 个");
        }
        return brandCountDao.countByBrandIds(new java.util.ArrayList<>(distinct));
    }

    @Override
    public int updateShowStatus(List<Long> ids, Integer showStatus) {
        PmsBrand pmsBrand = new PmsBrand();
        pmsBrand.setShowStatus(showStatus);
        PmsBrandExample pmsBrandExample = new PmsBrandExample();
        pmsBrandExample.createCriteria().andIdIn(ids);
        return brandMapper.updateByExampleSelective(pmsBrand, pmsBrandExample);
    }

    @Override
    public int updateFactoryStatus(List<Long> ids, Integer factoryStatus) {
        PmsBrand pmsBrand = new PmsBrand();
        pmsBrand.setFactoryStatus(factoryStatus);
        PmsBrandExample pmsBrandExample = new PmsBrandExample();
        pmsBrandExample.createCriteria().andIdIn(ids);
        return brandMapper.updateByExampleSelective(pmsBrand, pmsBrandExample);
    }
}
