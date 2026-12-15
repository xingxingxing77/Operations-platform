package com.dev.mall.mapper;

import com.dev.mall.model.UmsMerchant;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 商家主数据 Mapper；SQL 见 {@code UmsMerchantMapper.xml}（B-MT1）。 */
public interface UmsMerchantMapper {

    int insert(UmsMerchant row);

    UmsMerchant selectByPrimaryKey(Long id);

    /** 平台列表：keyword 同时匹配店名/商家编号，status 为空表示不限。 */
    List<UmsMerchant> selectList(@Param("keyword") String keyword, @Param("status") Integer status);

    int updateStatus(@Param("id") Long id, @Param("status") Integer status);
}
