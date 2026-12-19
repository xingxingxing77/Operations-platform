package com.dev.mall.mapper;

import com.dev.mall.model.UmsMerchant;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

/** 商家主数据 Mapper；SQL 见 {@code UmsMerchantMapper.xml}（B-MT1；B-MT9 加费率覆盖）。 */
public interface UmsMerchantMapper {

    int insert(UmsMerchant row);

    UmsMerchant selectByPrimaryKey(Long id);

    /** 平台列表：keyword 同时匹配店名/商家编号，status 为空表示不限。 */
    List<UmsMerchant> selectList(@Param("keyword") String keyword, @Param("status") Integer status);

    int updateStatus(@Param("id") Long id, @Param("status") Integer status);

    /** 设置/清除单商家费率覆盖；null 写入表示回退全局默认。 */
    int updateSettlementRate(@Param("id") Long id, @Param("commissionRate") BigDecimal commissionRate,
                             @Param("serviceFeeRate") BigDecimal serviceFeeRate);

    /** 改全局默认费率时复核：列出所有设了任一覆盖的商家。 */
    List<UmsMerchant> selectRateOverrides();
}
