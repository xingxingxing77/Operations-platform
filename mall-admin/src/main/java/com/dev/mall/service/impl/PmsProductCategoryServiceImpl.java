package com.dev.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.dao.PmsProductCategoryAttributeRelationDao;
import com.dev.mall.dao.PmsProductCategoryDao;
import com.dev.mall.dto.PmsProductCategoryParam;
import com.dev.mall.dto.PmsProductCategoryWithChildrenItem;
import com.dev.mall.mapper.PmsProductCategoryAttributeRelationMapper;
import com.dev.mall.mapper.PmsProductCategoryMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.*;
import com.dev.mall.service.PmsProductCategoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.CollectionUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * PmsProductCategoryService实现类
 */
@Service
public class PmsProductCategoryServiceImpl implements PmsProductCategoryService {
    private static final Logger LOGGER = LoggerFactory.getLogger(PmsProductCategoryServiceImpl.class);
    @Autowired
    private PmsProductCategoryMapper productCategoryMapper;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsProductCategoryAttributeRelationDao productCategoryAttributeRelationDao;
    @Autowired
    private PmsProductCategoryAttributeRelationMapper productCategoryAttributeRelationMapper;
    @Autowired
    private PmsProductCategoryDao productCategoryDao;
    @Override
    public int create(PmsProductCategoryParam pmsProductCategoryParam) {
        PmsProductCategory productCategory = new PmsProductCategory();
        productCategory.setProductCount(0);
        BeanUtils.copyProperties(pmsProductCategoryParam, productCategory);
        //没有父分类时为一级分类
        setCategoryLevel(productCategory);
        int count = productCategoryMapper.insertSelective(productCategory);
        //创建筛选属性关联
        List<Long> productAttributeIdList = pmsProductCategoryParam.getProductAttributeIdList();
        if(!CollectionUtils.isEmpty(productAttributeIdList)){
            insertRelationList(productCategory.getId(), productAttributeIdList);
        }
        return count;
    }

    /**
     * 批量插入商品分类与筛选属性关系表
     * @param productCategoryId 商品分类id
     * @param productAttributeIdList 相关商品筛选属性id集合
     */
    private void insertRelationList(Long productCategoryId, List<Long> productAttributeIdList) {
        List<PmsProductCategoryAttributeRelation> relationList = new ArrayList<>();
        for (Long productAttrId : productAttributeIdList) {
            PmsProductCategoryAttributeRelation relation = new PmsProductCategoryAttributeRelation();
            relation.setProductAttributeId(productAttrId);
            relation.setProductCategoryId(productCategoryId);
            relationList.add(relation);
        }
        productCategoryAttributeRelationDao.insertList(relationList);
    }

    @Override
    public int update(Long id, PmsProductCategoryParam pmsProductCategoryParam) {
        PmsProductCategory productCategory = new PmsProductCategory();
        productCategory.setId(id);
        BeanUtils.copyProperties(pmsProductCategoryParam, productCategory);
        setCategoryLevel(productCategory);
        //更新商品分类时要更新商品中的名称
        PmsProduct product = new PmsProduct();
        product.setProductCategoryName(productCategory.getName());
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andProductCategoryIdEqualTo(id);
        productMapper.updateByExampleSelective(product,example);
        //同时更新筛选属性的信息
        // 🔴 批305（T-42 同族）：`productAttributeIdList` **没提交**（null）⇒ 这一格**保持原样，⛔ 不清空**。
        //   改前是 `if(!isEmpty){删+插}else{删}` ⇒ "载荷缺键"与"提交空数组"挤在同一支 ⇒ **静默清空**一圈筛选属性，
        //   而调用方（脚本/第三方）少提交一个键不会报任何错（与批15/批298 修的那七类同形状；
        //   那批的 `replaceOnlyWhenSubmitted` 是同一条口径：**键在才动、键不在不碰**）。
        List<Long> attrIds = pmsProductCategoryParam.getProductAttributeIdList();
        if (attrIds == null) {
            LOGGER.info("T-42 同族：本次提交未带 productAttributeIdList ⇒ 分类 {} 的筛选属性保持原样（改前是整类清空）", id);
        } else {
            PmsProductCategoryAttributeRelationExample relationExample = new PmsProductCategoryAttributeRelationExample();
            relationExample.createCriteria().andProductCategoryIdEqualTo(id);
            productCategoryAttributeRelationMapper.deleteByExample(relationExample);
            if (!attrIds.isEmpty()) {
                insertRelationList(id, attrIds);
            }
        }
        return productCategoryMapper.updateByPrimaryKeySelective(productCategory);
    }

    @Override
    public List<PmsProductCategory> getList(Long parentId, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        PmsProductCategoryExample example = new PmsProductCategoryExample();
        example.setOrderByClause("sort desc");
        example.createCriteria().andParentIdEqualTo(parentId);
        return productCategoryMapper.selectByExample(example);
    }

    @Override
    public int delete(Long id) {
        // 🔴 批340 · 改前是一句裸 deleteByPrimaryKey：名下有在册商品也照删 ⇒ 每个商品的 product_category_id 悬空
        //   （分类页、商品编辑页的「分类信息」、门户按分类筛选全部坏掉），子分类也挂在不存在的父级下。
        //   仓里早把 transferProductCategory（批175/180）定为删前的规定动作，但**没人强制** —— 守卫补在服务端。
        PmsProductCategory category = productCategoryMapper.selectByPrimaryKey(id);
        if (category == null) {
            Asserts.fail("分类不存在：" + id);
        }
        PmsProductExample productExample = new PmsProductExample();
        productExample.createCriteria().andProductCategoryIdEqualTo(id).andDeleteStatusEqualTo(0);
        long products = productMapper.countByExample(productExample);
        if (products > 0) {
            Asserts.fail("该分类下还有 " + products + " 个在册商品，请先用分类转移口把它们挪走再删（⛔ 删除不会替你把商品变成悬空引用）");
        }
        PmsProductCategoryExample childExample = new PmsProductCategoryExample();
        childExample.createCriteria().andParentIdEqualTo(id);
        long children = productCategoryMapper.countByExample(childExample);
        if (children > 0) {
            Asserts.fail("该分类下还有 " + children + " 个子分类，请先处理子分类再删父分类");
        }
        // 分类↔筛选属性的关系随分类一起走：改前删完分类留下一批悬空行，属性面板会查出已经不存在的分类
        PmsProductCategoryAttributeRelationExample relationExample = new PmsProductCategoryAttributeRelationExample();
        relationExample.createCriteria().andProductCategoryIdEqualTo(id);
        productCategoryAttributeRelationMapper.deleteByExample(relationExample);
        return productCategoryMapper.deleteByPrimaryKey(id);
    }

    @Override
    public PmsProductCategory getItem(Long id) {
        return productCategoryMapper.selectByPrimaryKey(id);
    }

    @Override
    public int updateNavStatus(List<Long> ids, Integer navStatus) {
        PmsProductCategory productCategory = new PmsProductCategory();
        productCategory.setNavStatus(navStatus);
        PmsProductCategoryExample example = new PmsProductCategoryExample();
        example.createCriteria().andIdIn(ids);
        return productCategoryMapper.updateByExampleSelective(productCategory, example);
    }

    @Override
    public int updateShowStatus(List<Long> ids, Integer showStatus) {
        PmsProductCategory productCategory = new PmsProductCategory();
        productCategory.setShowStatus(showStatus);
        PmsProductCategoryExample example = new PmsProductCategoryExample();
        example.createCriteria().andIdIn(ids);
        return productCategoryMapper.updateByExampleSelective(productCategory, example);
    }

    @Override
    public List<PmsProductCategoryWithChildrenItem> listWithChildren() {
        return productCategoryDao.listWithChildren();
    }

    /**
     * 根据分类的parentId设置分类的level
     */
    private void setCategoryLevel(PmsProductCategory productCategory) {
        //没有父分类时为一级分类
        if (productCategory.getParentId() == 0) {
            productCategory.setLevel(0);
        } else {
            //有父分类时选择根据父分类level设置
            PmsProductCategory parentCategory = productCategoryMapper.selectByPrimaryKey(productCategory.getParentId());
            if (parentCategory != null) {
                productCategory.setLevel(parentCategory.getLevel() + 1);
            } else {
                productCategory.setLevel(0);
            }
        }
    }
}
