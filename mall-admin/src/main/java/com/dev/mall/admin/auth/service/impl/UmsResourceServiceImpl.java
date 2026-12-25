package com.dev.mall.admin.auth.service.impl;

import cn.hutool.core.util.StrUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.mapper.UmsResourceMapper;
import com.dev.mall.model.*;
import com.dev.mall.admin.auth.service.UmsResourceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 后台资源管理Service实现类
 */
@Service
public class UmsResourceServiceImpl implements UmsResourceService {
    @Autowired
    private UmsResourceMapper resourceMapper;
    /** 权限路径表只存文字（StringRedisTemplate 的哈希读写），不再经过带类名的 Jackson 转换器。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Value("${spring.application.name}")
    private String applicationName;
    @Override
    public int create(UmsResource umsResource) {
        umsResource.setCreateTime(new Date());
        int count = resourceMapper.insert(umsResource);
        initPathResourceMap();
        return count;
    }

    @Override
    public int update(Long id, UmsResource umsResource) {
        umsResource.setId(id);
        int count = resourceMapper.updateByPrimaryKeySelective(umsResource);
        initPathResourceMap();
        return count;
    }

    @Override
    public UmsResource getItem(Long id) {
        return resourceMapper.selectByPrimaryKey(id);
    }

    @Override
    public int delete(Long id) {
        int count = resourceMapper.deleteByPrimaryKey(id);
        initPathResourceMap();
        return count;
    }

    @Override
    public List<UmsResource> list(Long categoryId, String nameKeyword, String urlKeyword, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum,pageSize);
        UmsResourceExample example = new UmsResourceExample();
        UmsResourceExample.Criteria criteria = example.createCriteria();
        if(categoryId!=null){
            criteria.andCategoryIdEqualTo(categoryId);
        }
        if(StrUtil.isNotEmpty(nameKeyword)){
            criteria.andNameLike('%'+nameKeyword+'%');
        }
        if(StrUtil.isNotEmpty(urlKeyword)){
            criteria.andUrlLike('%'+urlKeyword+'%');
        }
        return resourceMapper.selectByExample(example);
    }

    @Override
    public List<UmsResource> listAll() {
        return resourceMapper.selectByExample(new UmsResourceExample());
    }

    @Override
    public Map<String,String> initPathResourceMap() {
        Map<String,String> pathResourceMap = new TreeMap<>();
        List<UmsResource> resourceList = resourceMapper.selectByExample(new UmsResourceExample());
        for (UmsResource resource : resourceList) {
            pathResourceMap.put("/"+applicationName+resource.getUrl(),resource.getId()+":"+resource.getName());
        }
        // 先覆盖写、再删多余 field：原来「先 del 再 hSetAll」的中间窗口里规则表是空的，那一刻所有已登记路径都不做权限校验
        // 2026-12-15 R-P4-6：读写改走 StringRedisTemplate（只存文字，值不带 JSON 引号/类名），网关按同一键和格式读取
        Map<Object, Object> oldRules = stringRedisTemplate.opsForHash().entries(AuthConstant.PATH_RESOURCE_MAP);
        stringRedisTemplate.opsForHash().putAll(AuthConstant.PATH_RESOURCE_MAP, pathResourceMap);
        List<Object> staleKeys = new ArrayList<>(oldRules.keySet());
        staleKeys.removeAll(pathResourceMap.keySet());
        if (!staleKeys.isEmpty()) {
            stringRedisTemplate.opsForHash().delete(AuthConstant.PATH_RESOURCE_MAP, staleKeys.toArray());
        }
        return pathResourceMap;

    }
}
