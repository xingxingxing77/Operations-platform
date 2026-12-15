package com.dev.mall.mapper;

import com.dev.mall.model.UmsMerchantUser;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 商家账号 Mapper；SQL 见 {@code UmsMerchantUserMapper.xml}（B-MT1）。 */
public interface UmsMerchantUserMapper {

    int insert(UmsMerchantUser row);

    UmsMerchantUser selectByPrimaryKey(Long id);

    UmsMerchantUser selectByUsername(@Param("username") String username);

    List<UmsMerchantUser> selectByMerchantId(@Param("merchantId") Long merchantId);

    int updateLoginTime(@Param("id") Long id);

    int updateStatus(@Param("id") Long id, @Param("status") Integer status);
}
