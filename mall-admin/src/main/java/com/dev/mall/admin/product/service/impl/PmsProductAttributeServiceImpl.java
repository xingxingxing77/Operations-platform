package com.dev.mall.admin.product.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.admin.product.dao.PmsProductAttributeDao;
import com.dev.mall.admin.product.dto.PmsProductAttributeParam;
import com.dev.mall.admin.product.dto.ProductAttrInfo;
import com.dev.mall.mapper.PmsProductAttributeCategoryMapper;
import com.dev.mall.mapper.PmsProductAttributeMapper;
import com.dev.mall.model.PmsProductAttribute;
import com.dev.mall.model.PmsProductAttributeCategory;
import com.dev.mall.model.PmsProductAttributeExample;
import com.dev.mall.admin.product.service.PmsProductAttributeService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 商品属性服务实现：属性的增删改查，并同步维护属性分类上的属性数/参数数计数。
 */
@Service
public class PmsProductAttributeServiceImpl implements PmsProductAttributeService {
    @Autowired
    private PmsProductAttributeMapper productAttributeMapper;
    @Autowired
    private PmsProductAttributeCategoryMapper productAttributeCategoryMapper;
    @Autowired
    private PmsProductAttributeDao productAttributeDao;

    @Override
    public List<PmsProductAttribute> getList(Long cid, Integer type, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        PmsProductAttributeExample example = new PmsProductAttributeExample();
        example.setOrderByClause("sort desc");
        example.createCriteria().andProductAttributeCategoryIdEqualTo(cid).andTypeEqualTo(type);
        return productAttributeMapper.selectByExample(example);
    }

    @Override
    public int create(PmsProductAttributeParam pmsProductAttributeParam) {
        PmsProductAttribute pmsProductAttribute = new PmsProductAttribute();
        BeanUtils.copyProperties(pmsProductAttributeParam, pmsProductAttribute);
        int count = productAttributeMapper.insertSelective(pmsProductAttribute);
        //新增商品属性以后需要更新商品属性分类数量
        PmsProductAttributeCategory pmsProductAttributeCategory = productAttributeCategoryMapper.selectByPrimaryKey(pmsProductAttribute.getProductAttributeCategoryId());
        if(pmsProductAttribute.getType()==0){
            pmsProductAttributeCategory.setAttributeCount(pmsProductAttributeCategory.getAttributeCount()+1);
        }else if(pmsProductAttribute.getType()==1){
            pmsProductAttributeCategory.setParamCount(pmsProductAttributeCategory.getParamCount()+1);
        }
        productAttributeCategoryMapper.updateByPrimaryKey(pmsProductAttributeCategory);
        return count;
    }

    @Override
    public int update(Long id, PmsProductAttributeParam productAttributeParam) {
        PmsProductAttribute pmsProductAttribute = new PmsProductAttribute();
        pmsProductAttribute.setId(id);
        BeanUtils.copyProperties(productAttributeParam, pmsProductAttribute);
        return productAttributeMapper.updateByPrimaryKeySelective(pmsProductAttribute);
    }

    @Override
    public PmsProductAttribute getItem(Long id) {
        return productAttributeMapper.selectByPrimaryKey(id);
    }

    @Override
    public int delete(List<Long> ids) {
        // 批删必须按每行自己的归属回退计数：只看第一行时，跨分类/混有属性与参数的批删
        // 会把别处的计数减错（属性数与参数数从此对不上）；且第一行不存在会在
        // selectByPrimaryKey 上 NPE、type 为 NULL 时拆箱也 NPE。
        // 做法：先按 ids 整批读回各行的 (分类, 类型)，删完再逐分类把两种计数各自回退。
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        PmsProductAttributeExample example = new PmsProductAttributeExample();
        example.createCriteria().andIdIn(ids);
        List<PmsProductAttribute> rows = productAttributeMapper.selectByExample(example);
        int count = productAttributeMapper.deleteByExample(example);
        if (count <= 0 || rows.isEmpty()) {
            return count;
        }
        // 分类 id -> [属性数, 参数数]
        Map<Long, int[]> perCategory = new HashMap<>();
        for (PmsProductAttribute row : rows) {
            if (row.getProductAttributeCategoryId() == null) {
                continue;
            }
            int[] buckets = perCategory.computeIfAbsent(row.getProductAttributeCategoryId(), k -> new int[2]);
            if (Integer.valueOf(0).equals(row.getType())) {
                buckets[0]++;
            } else if (Integer.valueOf(1).equals(row.getType())) {
                buckets[1]++;
            }
        }
        for (Map.Entry<Long, int[]> entry : perCategory.entrySet()) {
            PmsProductAttributeCategory category = productAttributeCategoryMapper.selectByPrimaryKey(entry.getKey());
            if (category == null) {
                continue;
            }
            int[] buckets = entry.getValue();
            if (buckets[0] > 0) {
                int current = category.getAttributeCount() == null ? 0 : category.getAttributeCount();
                category.setAttributeCount(Math.max(0, current - buckets[0]));
            }
            if (buckets[1] > 0) {
                int current = category.getParamCount() == null ? 0 : category.getParamCount();
                category.setParamCount(Math.max(0, current - buckets[1]));
            }
            productAttributeCategoryMapper.updateByPrimaryKey(category);
        }
        return count;
    }

    @Override
    public List<ProductAttrInfo> getProductAttrInfo(Long productCategoryId) {
        return productAttributeDao.getProductAttrInfo(productCategoryId);
    }
}
