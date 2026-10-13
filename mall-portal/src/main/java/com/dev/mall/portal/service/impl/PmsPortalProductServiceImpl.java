package com.dev.mall.portal.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.portal.dao.PortalProductDao;
import com.dev.mall.portal.domain.PmsPortalProductDetail;
import com.dev.mall.portal.domain.PmsProductCategoryNode;
import com.dev.mall.portal.service.PmsPortalProductService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 前台订单管理Service实现类
 */
@Service
public class PmsPortalProductServiceImpl implements PmsPortalProductService {
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsProductCategoryMapper productCategoryMapper;
    @Autowired
    private PmsBrandMapper brandMapper;
    @Autowired
    private PmsProductAttributeMapper productAttributeMapper;
    @Autowired
    private PmsProductAttributeValueMapper productAttributeValueMapper;
    @Autowired
    private PmsSkuStockMapper skuStockMapper;
    @Autowired
    private PmsProductLadderMapper productLadderMapper;
    @Autowired
    private PmsProductFullReductionMapper productFullReductionMapper;
    @Autowired
    private PortalProductDao portalProductDao;

    @Override
    public List<PmsProduct> search(String keyword, Long brandId, Long productCategoryId, Integer pageNum, Integer pageSize,
                                   Integer sort, BigDecimal minPrice, BigDecimal maxPrice) {
        if (minPrice != null && minPrice.signum() < 0) {
            Asserts.fail("价格区间不合法");
        }
        if (maxPrice != null && maxPrice.signum() < 0) {
            Asserts.fail("价格区间不合法");
        }
        if (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0) {
            Asserts.fail("价格区间不合法");
        }
        PageHelper.startPage(pageNum, pageSize);
        PmsProductExample example = new PmsProductExample();
        PmsProductExample.Criteria criteria = example.createCriteria();
        criteria.andDeleteStatusEqualTo(0);
        // 批341 · A11（台账 plan/09 §6）：改前只过 delete_status ⇒ 未上架商品在门户带价可见；
        // ES 那条搜索（EsProductDao.xml:41）早就是 delete_status = 0 and publish_status = 1
        // ⇒ 两个搜索口口径归一到这里（publish_status：0->下架；1->上架，mall.sql:1095）。
        criteria.andPublishStatusEqualTo(1);
        // 批341 · A12：通配符与转义符本身先转掉（同批247 OmsPortalOrderServiceImpl 订单号那条的形状）
        // ⇒ 用户输 "100%" 搜的是字面量，不会因输入里带 % 变成"整张表都算命中"（MySQL 默认转义符就是反斜杠）。
        String sn = keyword == null ? "" : keyword.trim();
        if (StrUtil.isNotEmpty(sn)) {
            criteria.andNameLike("%" + sn.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (brandId != null) {
            criteria.andBrandIdEqualTo(brandId);
        }
        if (productCategoryId != null) {
            criteria.andProductCategoryIdEqualTo(productCategoryId);
        }
        // 批30 N-11：价格区间。只给一端就是半开区间（不是"两端都得传"那种奇怪约束）
        if (minPrice != null) {
            criteria.andPriceGreaterThanOrEqualTo(minPrice);
        }
        if (maxPrice != null) {
            criteria.andPriceLessThanOrEqualTo(maxPrice);
        }
        //1->按新品；2->按销量；3->价格从低到高；4->价格从高到低
        if (sort == 1) {
            example.setOrderByClause("id desc");
        } else if (sort == 2) {
            example.setOrderByClause("sale desc");
        } else if (sort == 3) {
            example.setOrderByClause("price asc");
        } else if (sort == 4) {
            example.setOrderByClause("price desc");
        }
        return productMapper.selectByExample(example);
    }

    @Override
    public List<PmsProductCategoryNode> categoryTreeList() {
        PmsProductCategoryExample example = new PmsProductCategoryExample();
        List<PmsProductCategory> allList = productCategoryMapper.selectByExample(example);
        List<PmsProductCategoryNode> result = allList.stream()
                .filter(item -> item.getParentId().equals(0L))
                .map(item -> covert(item, allList)).collect(Collectors.toList());
        return result;
    }

    @Override
    public PmsPortalProductDetail detail(Long id) {
        PmsPortalProductDetail result = new PmsPortalProductDetail();
        //获取商品信息
        PmsProduct product = productMapper.selectByPrimaryKey(id);
        // 🔴 批338 · 改前查不到就直接 product.getBrandId() ⇒ 裸 HTTP 500。这条口在网关匿名白名单里
        //   （/mall-portal/product/**），所以任何一个人扫一个不存在的 id 就能打出一枚 500 与一行堆栈日志。
        //   形状与后台那侧一致（PmsProductServiceImpl#update：不存在或已删除都归一句业务失败）。
        if (product == null || Integer.valueOf(1).equals(product.getDeleteStatus())) {
            Asserts.fail("商品不存在或已删除");
        }
        result.setProduct(product);
        //获取品牌信息
        PmsBrand brand = brandMapper.selectByPrimaryKey(product.getBrandId());
        result.setBrand(brand);
        //获取商品属性信息
        PmsProductAttributeExample attributeExample = new PmsProductAttributeExample();
        attributeExample.createCriteria().andProductAttributeCategoryIdEqualTo(product.getProductAttributeCategoryId());
        List<PmsProductAttribute> productAttributeList = productAttributeMapper.selectByExample(attributeExample);
        result.setProductAttributeList(productAttributeList);
        //获取商品属性值信息
        if(CollUtil.isNotEmpty(productAttributeList)){
            List<Long> attributeIds = productAttributeList.stream().map(PmsProductAttribute::getId).collect(Collectors.toList());
            PmsProductAttributeValueExample attributeValueExample = new PmsProductAttributeValueExample();
            attributeValueExample.createCriteria().andProductIdEqualTo(product.getId())
                    .andProductAttributeIdIn(attributeIds);
            List<PmsProductAttributeValue> productAttributeValueList = productAttributeValueMapper.selectByExample(attributeValueExample);
            result.setProductAttributeValueList(productAttributeValueList);
        }
        //获取商品SKU库存信息
        PmsSkuStockExample skuExample = new PmsSkuStockExample();
        skuExample.createCriteria().andProductIdEqualTo(product.getId());
        List<PmsSkuStock> skuStockList = skuStockMapper.selectByExample(skuExample);
        result.setSkuStockList(skuStockList);
        //商品阶梯价格设置（批338：promotion_type 可空，⛔ 不许再写 ==3 这种拆箱比较）
        if(Integer.valueOf(3).equals(product.getPromotionType())){
            PmsProductLadderExample ladderExample = new PmsProductLadderExample();
            ladderExample.createCriteria().andProductIdEqualTo(product.getId());
            List<PmsProductLadder> productLadderList = productLadderMapper.selectByExample(ladderExample);
            result.setProductLadderList(productLadderList);
        }
        //商品满减价格设置（批338：同上，NULL 走"不加载该类配置"，不是 500）
        if(Integer.valueOf(4).equals(product.getPromotionType())){
            PmsProductFullReductionExample fullReductionExample = new PmsProductFullReductionExample();
            fullReductionExample.createCriteria().andProductIdEqualTo(product.getId());
            List<PmsProductFullReduction> productFullReductionList = productFullReductionMapper.selectByExample(fullReductionExample);
            result.setProductFullReductionList(productFullReductionList);
        }
        //商品可用优惠券
        result.setCouponList(portalProductDao.getAvailableCouponList(product.getId(),product.getProductCategoryId()));
        return result;
    }


    /**
     * 初始对象转化为节点对象
     */
    private PmsProductCategoryNode covert(PmsProductCategory item, List<PmsProductCategory> allList) {
        PmsProductCategoryNode node = new PmsProductCategoryNode();
        BeanUtils.copyProperties(item, node);
        List<PmsProductCategoryNode> children = allList.stream()
                .filter(subItem -> subItem.getParentId().equals(item.getId()))
                .map(subItem -> covert(subItem, allList)).collect(Collectors.toList());
        node.setChildren(children);
        return node;
    }
}
