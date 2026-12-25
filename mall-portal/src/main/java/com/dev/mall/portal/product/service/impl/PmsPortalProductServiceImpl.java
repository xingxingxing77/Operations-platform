package com.dev.mall.portal.product.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.*;
import org.springframework.util.StringUtils;
import com.dev.mall.model.*;
import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.product.dto.PmsPortalProductDetail;
import com.dev.mall.portal.product.dto.PmsProductCategoryNode;
import com.dev.mall.portal.product.service.PmsPortalProductService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 前台商品查询 Service 实现。
 *
 * <p>提供关键词搜索、商品分类树与商品详情聚合（品牌、属性、SKU 库存、阶梯/满减价格、可用优惠券）。
 * 详情接口在网关匿名白名单（/mall-portal/product/**）内开放，商品不存在或已删除时统一返回业务失败，
 * 而不是抛出 500。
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
    @Autowired
    private UmsMerchantMapper umsMerchantMapper;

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
        // 只过滤 delete_status 的话，未上架商品也会在门户带价可见；ES 搜索（EsProductDao.xml）同样
        // 要求 delete_status=0 且 publish_status=1，这里保持同一条件，两个搜索入口结果一致
        // （publish_status：0->下架；1->上架）。
        criteria.andPublishStatusEqualTo(1);
        // 通配符（% _）与转义符（\）本身先转义掉，用户输入 "100%" 搜的是字面量，
        // 不会因输入里带 % 而把任意串都算成命中（MySQL 默认转义符就是反斜杠）。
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
        // 价格区间允许只传一端，此时为半开区间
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
        List<PmsProduct> products = productMapper.selectByExample(example);
        fillMerchantNames(products);
        return products;
    }

    /**
     * 补展示用店铺名：merchant_id=0 为平台自营（不建 ums_merchant 行），其余查 ums_merchant.name；
     * 同一页多商品按 merchantId 缓存，避免重复查库。
     */
    private void fillMerchantNames(List<PmsProduct> products) {
        if (CollUtil.isEmpty(products)) {
            return;
        }
        java.util.Map<Long, String> nameCache = new java.util.HashMap<>();
        for (PmsProduct product : products) {
            Long merchantId = product.getMerchantId() == null ? MerchantConstant.PLATFORM_MERCHANT_ID : product.getMerchantId();
            String merchantName = nameCache.computeIfAbsent(merchantId, id -> {
                if (id == MerchantConstant.PLATFORM_MERCHANT_ID) {
                    return MerchantConstant.PLATFORM_MERCHANT_NAME;
                }
                UmsMerchant merchant = umsMerchantMapper.selectByPrimaryKey(id);
                return merchant != null && StringUtils.hasText(merchant.getName())
                        ? merchant.getName() : "未知商家";
            });
            product.setMerchantName(merchantName);
        }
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
        // 商品不存在或已删除时返回业务失败，不能直接往下取字段：详情接口在网关匿名白名单
        // （/mall-portal/product/**）内，直接取 product.getBrandId() 会抛空指针变成裸 500，
        // 任何人扫一个不存在的 id 就能打出 500 与一行堆栈日志。处理方式与后台 PmsProductServiceImpl#update 一致。
        if (product == null || Integer.valueOf(1).equals(product.getDeleteStatus())) {
            Asserts.fail("商品不存在或已删除");
        }
        fillMerchantNames(java.util.Collections.singletonList(product));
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
        //商品阶梯价格设置（promotion_type 可能为 null，必须用包装类型 equals 比较，避免拆箱空指针）
        if(Integer.valueOf(3).equals(product.getPromotionType())){
            PmsProductLadderExample ladderExample = new PmsProductLadderExample();
            ladderExample.createCriteria().andProductIdEqualTo(product.getId());
            List<PmsProductLadder> productLadderList = productLadderMapper.selectByExample(ladderExample);
            result.setProductLadderList(productLadderList);
        }
        //商品满减价格设置（同上：promotion_type 为 null 时直接跳过，不加载该类配置，而不是报错）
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
