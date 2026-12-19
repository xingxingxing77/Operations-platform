package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantRateLog;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_rate_log 基础 Mapper；SQL 见 {@code OmsMerchantRateLogMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantRateLogMapper {

    int insert(OmsMerchantRateLog row);

    OmsMerchantRateLog selectByPrimaryKey(@Param("id") Long id);

    List<OmsMerchantRateLog> selectList(@Param("merchantId") Long merchantId);
}
