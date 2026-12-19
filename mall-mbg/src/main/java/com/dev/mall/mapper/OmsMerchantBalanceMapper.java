package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantBalance;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_balance 基础 Mapper；SQL 见 {@code OmsMerchantBalanceMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantBalanceMapper {

    int insert(OmsMerchantBalance row);

    OmsMerchantBalance selectByPrimaryKey(@Param("merchantId") Long merchantId);

    int updateByPrimaryKey(OmsMerchantBalance row);
}
