package com.dev.mall.admin.product.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.product.dto.PmsBrandParam;
import com.dev.mall.mapper.PmsBrandMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsBrand;
import com.dev.mall.model.PmsBrandExample;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductExample;
import com.dev.mall.admin.product.service.PmsBrandService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 商品品牌管理 Service 实现。
 *
 * <p>品牌的增删改查与显示/厂商状态批量更新。删除品牌前必须在服务端校验名下没有在册商品
 * （前端拦截只是提示，不构成保护）；品牌名变更时同步更新商品表中的冗余品牌名。
 */
@Service
public class PmsBrandServiceImpl implements PmsBrandService {

    /** 一次批量计数的 id 数上限（覆盖分页 5~20 行的两倍余量；超出必须报错，不静默截断）。 */
    static final int MAX_COUNT_IDS = 200;
    @Autowired
    private PmsBrandMapper brandMapper;
    @Autowired
    private PmsProductMapper productMapper;
    /** 品牌计数的只读 DAO（计数规则与手写原因见 {@code PmsBrandCountDao} 的类注释）。 */
    @Autowired
    private com.dev.mall.admin.product.dao.PmsBrandCountDao brandCountDao;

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
        // 删除前置：名下有在册商品就拒绝，否则品牌删掉后商品会留下悬空 brand_id 与陈旧 brand_name；
        // /brand/counts 只是给前端看的提示，前端拦不等于服务端受保护。
        assertBrandHasNoProducts(id);
        return brandMapper.deleteByPrimaryKey(id);
    }

    /**
     * 品牌删除的服务端前置校验：名下在册商品数必须为 0。
     * 计数规则与 {@code /brand/counts} 同源（只算 delete_status=0），不另立一套「什么算在用」。
     */
    private void assertBrandHasNoProducts(Long brandId) {
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andBrandIdEqualTo(brandId).andDeleteStatusEqualTo(0);
        long products = productMapper.countByExample(example);
        if (products > 0) {
            Asserts.fail("品牌 " + brandId + " 下还有 " + products + " 个在册商品，请先改品牌或下架再删");
        }
    }

    @Override
    public int deleteBrand(List<Long> ids) {
        // 空集合早退：MBG 的 andIdIn(空列表) 会抛 RuntimeException，表现为裸 HTTP 500
        if (ids == null || ids.isEmpty()) {
            Asserts.fail("没有需要删除的品牌");
        }
        for (Long id : ids) {
            assertBrandHasNoProducts(id);
        }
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
     * 入参守卫 + 一次批量查（不做逐行 count）。
     *
     * <p>为什么先归一化再查库：空集合传给 DAO 会生成 {@code IN ()} 语法错误（SQL 异常，运营没选中任何行也会收到 500），
     * 而两万个 id 的 {@code IN} 列表会把这条本来很轻的查询拖成慢查询。两种都在发出去之前挡掉。
     */
    @Override
    public java.util.List<com.dev.mall.admin.product.dto.PmsBrandCount> countProductsAndComments(java.util.List<Long> brandIds) {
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
